data "aws_ssm_parameter" "ecs_ami" {
  name = "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended/image_id"
}

resource "aws_ecr_repository" "app" {
  name                 = var.name
  image_tag_mutability = "MUTABLE"
  force_delete         = true

  image_scanning_configuration {
    scan_on_push = true
  }
}

resource "aws_ecr_lifecycle_policy" "app" {
  repository = aws_ecr_repository.app.name
  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "Keep the last 5 images; storage counts against credits"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 5 }
      action       = { type = "expire" }
    }]
  })
}

resource "aws_ecs_cluster" "main" {
  name = var.name
}

resource "aws_cloudwatch_log_group" "app" {
  name              = "/ecs/${var.name}"
  retention_in_days = 7
}

resource "aws_launch_template" "ecs" {
  name_prefix            = "${var.name}-"
  image_id               = data.aws_ssm_parameter.ecs_ami.insecure_value
  instance_type          = var.instance_type
  vpc_security_group_ids = [aws_security_group.instance.id]

  iam_instance_profile {
    arn = aws_iam_instance_profile.instance.arn
  }

  # IMDSv2 only, hop limit 1: bridge-mode containers sit one network hop
  # beyond the host, so they can't reach the instance role's credentials.
  metadata_options {
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  block_device_mappings {
    device_name = "/dev/xvda"
    ebs {
      volume_size           = 30
      volume_type           = "gp3"
      encrypted             = true
      delete_on_termination = true
    }
  }

  # The host directories exist at the exact paths the task mounts them at,
  # because sibling build containers are created by the host's Docker daemon
  # and resolve bind-mount paths on the host, not inside the service container.
  user_data = base64encode(<<-EOT
    #!/bin/bash
    echo "ECS_CLUSTER=${aws_ecs_cluster.main.name}" >> /etc/ecs/ecs.config
    mkdir -p /opt/springshift/runs /root/.migration-agent
  EOT
  )
}

resource "aws_autoscaling_group" "ecs" {
  name                = var.name
  min_size            = var.instance_count
  max_size            = var.instance_count
  desired_capacity    = var.instance_count
  vpc_zone_identifier = aws_subnet.public[*].id

  launch_template {
    id      = aws_launch_template.ecs.id
    version = "$Latest"
  }

  tag {
    key                 = "Name"
    value               = var.name
    propagate_at_launch = true
  }
}

resource "aws_ecs_task_definition" "app" {
  family                   = var.name
  network_mode             = "bridge"
  requires_compatibilities = ["EC2"]
  execution_role_arn       = aws_iam_role.task_execution.arn

  volume {
    name      = "docker-sock"
    host_path = "/var/run/docker.sock"
  }

  volume {
    name      = "runs"
    host_path = "/opt/springshift/runs"
  }

  volume {
    name      = "agent-home"
    host_path = "/root/.migration-agent"
  }

  container_definitions = jsonencode([{
    name              = var.name
    image             = "${aws_ecr_repository.app.repository_url}:latest"
    essential         = true
    memoryReservation = 1024
    command           = ["--runs-dir", "/opt/springshift/runs"]
    portMappings      = [{ containerPort = 8080, hostPort = 8080, protocol = "tcp" }]
    mountPoints = [
      { sourceVolume = "docker-sock", containerPath = "/var/run/docker.sock" },
      { sourceVolume = "runs", containerPath = "/opt/springshift/runs" },
      { sourceVolume = "agent-home", containerPath = "/root/.migration-agent" },
    ]
    secrets = [for env_name in local.secret_env_names : {
      name      = env_name
      valueFrom = aws_ssm_parameter.secret[env_name].arn
    }]
    healthCheck = {
      command     = ["CMD-SHELL", "curl -fsS http://localhost:8080/health || exit 1"]
      interval    = 30
      timeout     = 5
      retries     = 3
      startPeriod = 30
    }
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        "awslogs-group"         = aws_cloudwatch_log_group.app.name
        "awslogs-region"        = var.region
        "awslogs-stream-prefix" = "app"
      }
    }
  }])
}

resource "aws_service_discovery_private_dns_namespace" "main" {
  name = "${var.name}.internal"
  vpc  = aws_vpc.main.id
}

# SRV records so API Gateway learns both the host IP and the host port.
resource "aws_service_discovery_service" "app" {
  name = "api"

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.main.id
    routing_policy = "MULTIVALUE"

    dns_records {
      type = "SRV"
      ttl  = 10
    }
  }

  # Cloud Map trusts ECS's own task health reports instead of probing itself.
  health_check_custom_config {}
}

resource "aws_ecs_service" "app" {
  name            = var.name
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.app.arn
  desired_count   = var.instance_count
  launch_type     = "EC2"

  # One host and a fixed host port: the old task has to stop before the new
  # one can bind 8080, so deployments are stop-then-start.
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  service_registries {
    registry_arn   = aws_service_discovery_service.app.arn
    container_name = var.name
    container_port = 8080
  }
}

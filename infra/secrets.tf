# SSM Parameter Store SecureString (standard tier is free) rather than
# Secrets Manager. Terraform only creates each parameter with a placeholder
# and then ignores its value, so real keys are set out-of-band with
# `aws ssm put-parameter --overwrite` and never appear in .tf files or in
# terraform.tfstate.

locals {
  secret_env_names = ["GROQ_API_KEY", "OPENROUTER_API_KEY", "SPRINGSHIFT_API_TOKEN"]
}

resource "aws_ssm_parameter" "secret" {
  for_each = toset(local.secret_env_names)

  name  = "/${var.name}/${each.key}"
  type  = "SecureString"
  value = "SET_ME_OUT_OF_BAND"

  lifecycle {
    ignore_changes = [value]
  }
}

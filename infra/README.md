# Deploying SpringShift as a cloud service

`migration-agent serve` runs the same migrate pipeline as the CLI behind an
authenticated, asynchronous HTTP job API. This directory deploys it to AWS
for $0 on a new account's Free plan.

```
client ──HTTPS──▶ API Gateway (HTTP API, throttled)
                    │ VPC link
                    ▼
                  Cloud Map (SRV: host IP + port)
                    │
                    ▼
        EC2 host (ECS, bridge networking, no inbound from internet)
          ├─ springshift task  ── /var/run/docker.sock ──┐
          └─ sibling sandbox build containers  ◀──────────┘
```

## Why it's shaped like this

| Decision | Reason |
|---|---|
| ECS on **EC2**, not Fargate | Builds run in Testcontainers sandboxes, which need a real Docker daemon. Fargate gives a container no Docker daemon, so the real pipeline can't run there. |
| Docker-outside-of-Docker | The task mounts the host's `docker.sock`, so build containers run as siblings on the host. The host daemon resolves bind-mount paths on the host, so `/opt/springshift/runs` and `/root/.migration-agent` are mounted at identical paths on both sides. |
| Ryuk disabled, startup sweep instead | Ryuk needs a network path from the service container back to a host-published port. On Docker Desktop that path doesn't exist at all, so it failed in local testing. The server removes its own labelled orphan containers at startup instead. |
| No NAT gateway | A NAT gateway costs ~$32/month by itself. The host gets a public IP for egress, but its security group only accepts traffic from the VPC link. |
| Bridge networking, not awsvpc | awsvpc tasks on EC2 can't get a public IP, so they'd need the NAT gateway. |
| API Gateway in front | You get a managed HTTPS endpoint without buying a domain or certificate, and the bearer token never crosses the internet in plaintext. |
| SSM Parameter Store, not Secrets Manager | Standard SecureString parameters are always free, and ECS injects them the same way. |
| Secrets set out-of-band | Terraform creates placeholder parameters and ignores their values, so real keys never land in `.tf` files or `terraform.tfstate`. |
| GitHub OIDC, no access keys | The deploy role can only be assumed by this repo's `main` branch. It can push one image and redeploy one service, nothing else. |
| No SSH | The host has SSM Session Manager. Port 22 is never opened. |

## Security note: `docker.sock` is root on the host

Any process that can use the Docker socket can start a privileged container
and take over the host. These mitigations limit the damage; they don't remove
the risk:

- The host is single-purpose, with nothing else on it worth taking.
- Inbound traffic only comes through API Gateway, and every job route needs the bearer token (compared in constant time).
- `repoUrl` must be `https://github.com/<owner>/<repo>` and `commit` a full SHA, so the server can't be pointed at `file://` paths or internal hosts.
- IMDSv2 is required with a hop limit of 1, so bridge-mode containers can't fetch the instance role's credentials.
- The service gets no AWS task role at all.

## Cost on the Free plan

New AWS accounts can pick the **Free plan**: $100 in credits ($200 if you
complete the onboarding tasks), valid for 6 months. Free-plan accounts are
never billed. When the plan ends, the account closes unless you upgrade.

What spends credits: the `m7i-flex.large` instance (free-plan eligible),
its public IPv4 address, and the 30 GB EBS volume. **Run
`terraform apply -var instance_count=0` whenever you're not demoing.**
Running it 24/7 would use up $200 before the 6 months are out.

## Status

| Piece | Status |
|---|---|
| `serve` job API | Unit-tested, and verified end to end in a local container that drives the host's Docker daemon through identical-path mounts (Docker Desktop). A real spring-petclinic job submitted through the HTTP API finished `resolved: true`: 41/41 tests passing on JDK 17, a Boot 3.5.16 parent, and no sandbox containers left behind. It took about 23 minutes because the Maven cache started empty. |
| Problems found by that verification | Two, both fixed. First, Ryuk couldn't connect back to the host, which is why it's now disabled in favour of a labelled startup sweep. Second, the 20-minute recipe timeout was too short for an empty Maven cache, which every fresh host starts with; the server default is now 2400s. Both times the job failed honestly with `resolved: false` rather than reporting a false success. |
| Docker image | Builds locally. `.env` confirmed absent from the image. |
| Terraform | Passes `terraform fmt` and `terraform validate` locally (Terraform 1.17.0, AWS provider 6.70.0, pinned in `.terraform.lock.hcl`), and CI runs the same checks on every push. Not applied to a real account yet. |
| API Gateway → VPC link → Cloud Map → bridge-mode ECS (SRV) | Not tested until the first real deploy. It's the most likely thing to need a fix. |
| Cloud Map on the Free plan | Unconfirmed. AWS says the Free plan is "limited to select services". |

## Deploying

1. **Create the AWS account yourself** and choose the Free plan. Then create an
   admin user through IAM Identity Center so you're not working as root.
   Install the AWS CLI and Terraform, and run `aws configure sso`.
2. Apply the infrastructure:
   ```bash
   cd infra
   terraform init
   terraform apply -var alert_email=you@example.com
   ```
3. Set the secrets. Read each value with `read -rs` so it never lands in shell history:
   ```bash
   read -rs GROQ && aws ssm put-parameter --name /springshift/GROQ_API_KEY --type SecureString --overwrite --value "$GROQ"
   read -rs OR && aws ssm put-parameter --name /springshift/OPENROUTER_API_KEY --type SecureString --overwrite --value "$OR"
   TOKEN=$(openssl rand -hex 32)   # keep this in a password manager; clients send it as a bearer token
   aws ssm put-parameter --name /springshift/SPRINGSHIFT_API_TOKEN --type SecureString --overwrite --value "$TOKEN"
   ```
4. In GitHub, under Settings → Secrets and variables → Actions → **Variables**,
   set `AWS_DEPLOY_ROLE_ARN` (from `terraform output deploy_role_arn`) and
   `AWS_REGION`.
5. Run the **Deploy** workflow from the Actions tab. It runs the tests,
   pushes the image to ECR, and rolls the ECS service.
6. Use it:
   ```bash
   API=$(terraform output -raw api_url)
   curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -X POST "$API/jobs" \
     -d '{"repoUrl":"https://github.com/spring-projects/spring-petclinic.git","commit":"276880edef4c3d1029865d19d6d28e982b9d4d01"}'
   curl -H "Authorization: Bearer $TOKEN" "$API/jobs/<jobId>"         # status, then the full report
   curl -H "Authorization: Bearer $TOKEN" "$API/jobs/<jobId>/trace"   # agent trace, if the loop ran
   ```
7. When you're done: `terraform apply -var instance_count=0` to pause, or `terraform destroy` to tear it all down.

## Known limitations

- Job metadata is in memory, so a restart forgets it. Reports and traces stay on disk under `/opt/springshift/runs`.
- There's one worker host and one job at a time. That's on purpose: each sandboxed build reserves 4 GB.
- The task runs the mutable `:latest` image tag. Each push also gets an immutable SHA tag.

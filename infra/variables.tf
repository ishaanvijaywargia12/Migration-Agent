variable "region" {
  type    = string
  default = "ap-south-1"
}

variable "name" {
  type    = string
  default = "springshift"
}

variable "instance_type" {
  description = "Free-plan eligible as of 2026; 8 GiB is the floor for a 4 GiB sandboxed Maven build plus the service itself."
  type        = string
  default     = "m7i-flex.large"
}

variable "instance_count" {
  description = "Set to 0 when not demoing. The instance (plus its public IPv4 and EBS volume) is what draws down free-plan credits."
  type        = number
  default     = 1

  validation {
    condition     = contains([0, 1], var.instance_count)
    error_message = "One worker host at most: the sandbox and its identical-path mounts assume a single instance."
  }
}

variable "github_repository" {
  description = "owner/repo allowed to deploy via GitHub Actions OIDC."
  type        = string
  default     = "ishaanvijaywargia12/Migration-Agent"
}

variable "alert_email" {
  description = "Where the credit-burn budget alert goes. Empty disables the budget."
  type        = string
  default     = ""
}

variable "monthly_budget_usd" {
  type    = number
  default = 15
}

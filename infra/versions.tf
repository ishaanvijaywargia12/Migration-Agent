terraform {
  required_version = ">= 1.6"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }

  # Local state on purpose: a remote S3 backend needs its own bootstrap and
  # isn't free forever. State contains no secret values (see secrets.tf).
}

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project   = "springshift"
      ManagedBy = "terraform"
    }
  }
}

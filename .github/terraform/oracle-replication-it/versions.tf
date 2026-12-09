terraform {
  required_version = ">= 1.7"

  backend "s3" {}

  # Exact versions, so that CI does not run a new provider release without review.
  # Keep in sync with .terraform.lock.hcl.
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.75.0"
    }
  }
}

provider "aws" {
  alias  = "primary"
  region = var.primary_region
}

provider "aws" {
  alias  = "secondary"
  region = var.secondary_region
}


terraform {
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    http = {
      source  = "hashicorp/http"
      version = "~> 3.0"
    }
  }
  backend "s3" {
    # parameterize purpose settings are taken inline at utils.iacDeploy()
    use_lockfile = true
  }
}

provider "aws" {
  region = var.region
}

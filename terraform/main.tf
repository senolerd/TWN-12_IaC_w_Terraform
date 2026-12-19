module "vpc" {
  source        = "./modules/aws-infra"
  project_name  = var.project_name
  region        = var.region
  subnets       = var.subnets
  vpc_cidr      = var.vpc_cidr
  instance_type = var.instance_type
  keypair_name  = var.keypair_name
  aws_ami_term  = var.aws_ami_term
}

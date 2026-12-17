vpc_cidr     = "10.10.0.0/16"
subnets = {
  public  = { cidr = "10.10.1.0/24" }
  private = { cidr = "10.10.2.0/24" }
}

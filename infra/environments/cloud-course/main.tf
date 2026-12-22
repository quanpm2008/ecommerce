locals {
  name   = "ecommerce-cloud-course"
  region = "ap-southeast-1"
  tags   = { Project = "ecommerce", Environment = "cloud-course", ProjectEndAt = var.project_end_at }
  azs    = slice(data.aws_availability_zones.available.names, 0, 2)
  hosts = merge(
    var.retain_legacy_app_hosts ? {
      a = { instance_type = "t3.large", private_ip = "10.42.1.10", root_gib = 20 }
      b = { instance_type = "t3.large", private_ip = "10.42.1.20", root_gib = 20 }
      c = { instance_type = "t3.large", private_ip = "10.42.1.30", root_gib = 20 }
    } : {},
    { d = { instance_type = "t3.medium", private_ip = "10.42.1.40", root_gib = 12 } }
  )
  host_services = {
    a = toset(["discovery-service", "identity-service", "gateway-service"])
    b = toset(["product-service", "cart-service", "order-service"])
    c = toset(["payment-service", "finance-service", "notification-service", "payment-simulator"])
    d = toset([])
  }
  services     = setunion(local.host_services.a, local.host_services.b, local.host_services.c, toset(["kafka"]))
  repositories = setunion(local.host_services.a, local.host_services.b, local.host_services.c)
  data_disks = merge(
    var.retain_legacy_simulator_volume ? { c = { gib = 5, mount = "/srv/ecommerce/simulator" } } : {},
    { d = { gib = 30, mount = "/srv/ecommerce/kafka" } }
  )
  state_bucket = "ecommerce-tfstate-${var.aws_account_id}-${local.region}"
}
data "aws_availability_zones" "available" { state = "available" }

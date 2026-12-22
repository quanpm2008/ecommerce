resource "aws_vpc" "main" {
  cidr_block           = "10.42.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = local.name }
}
locals {
  subnet_az      = { one = local.azs[0], two = local.azs[1] }
  public_cidrs   = { one = "10.42.1.0/24", two = "10.42.2.0/24" }
  database_cidrs = { one = "10.42.11.0/24", two = "10.42.12.0/24" }
}
resource "aws_subnet" "public" {
  for_each                = local.public_cidrs
  vpc_id                  = aws_vpc.main.id
  cidr_block              = each.value
  availability_zone       = local.subnet_az[each.key]
  map_public_ip_on_launch = false
  tags                    = { Name = "${local.name}-public-${each.key}" }
}
resource "aws_subnet" "database" {
  for_each                = local.database_cidrs
  vpc_id                  = aws_vpc.main.id
  cidr_block              = each.value
  availability_zone       = local.subnet_az[each.key]
  map_public_ip_on_launch = false
}
resource "aws_internet_gateway" "main" { vpc_id = aws_vpc.main.id }
resource "aws_route_table" "public" { vpc_id = aws_vpc.main.id }
resource "aws_route" "internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.main.id
}
resource "aws_route_table_association" "public" {
  for_each       = aws_subnet.public
  subnet_id      = each.value.id
  route_table_id = aws_route_table.public.id
}
resource "aws_route_table" "database" { vpc_id = aws_vpc.main.id }
resource "aws_route_table_association" "database" {
  for_each       = aws_subnet.database
  subnet_id      = each.value.id
  route_table_id = aws_route_table.database.id
}
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.${local.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.public.id]
}
resource "aws_security_group" "alb" {
  name        = "${local.name}-alb"
  description = "The only Internet-facing entry point"
  vpc_id      = aws_vpc.main.id
}
resource "aws_vpc_security_group_ingress_rule" "api_gateway_alb" {
  count                        = var.access_mode == "api_gateway" ? 1 : 0
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.api_gateway_vpc_link[0].id
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
}

resource "aws_vpc_security_group_ingress_rule" "public_edge" {
  for_each          = var.access_mode == "public" ? toset(["80", "443"]) : toset([])
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = tonumber(each.value)
  to_port           = tonumber(each.value)
}
resource "aws_vpc_security_group_ingress_rule" "cloudfront_edge" {
  count                        = var.access_mode == "cloudfront" ? 1 : 0
  security_group_id            = aws_security_group.alb.id
  prefix_list_id               = data.aws_ec2_managed_prefix_list.cloudfront_origin_facing[0].id
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
}
resource "aws_security_group" "host" {
  for_each    = local.hosts
  name        = "${local.name}-${each.key}"
  description = "Private service traffic and SSM; no SSH or public ingress"
  vpc_id      = aws_vpc.main.id
}
resource "aws_security_group" "database" {
  name   = "${local.name}-database"
  vpc_id = aws_vpc.main.id
}
locals {
  service_flows = { for key, flow in merge(
    { alb_gateway = { source = "alb", target = "a", port = 8081 }, alb_simulator = { source = "alb", target = "c", port = 8089 } },
    { for entry in setproduct(["b", "c"], [8761, 8083]) : "${entry[0]}_a_${entry[1]}" => { source = entry[0], target = "a", port = entry[1] } },
    { for entry in setproduct(["a", "c", "b"], [8080, 8085, 8087]) : "${entry[0]}_b_${entry[1]}" => { source = entry[0], target = "b", port = entry[1] } },
    { for entry in setproduct(["a", "b", "c"], [8082, 8084, 8086]) : "${entry[0]}_c_${entry[1]}" => { source = entry[0], target = "c", port = entry[1] } },
    { for host in ["a", "b", "c"] : "${host}_d_9092" => { source = host, target = "d", port = 9092 } },
    { for host in ["a", "b", "c"] : "${host}_database_5432" => { source = host, target = "database", port = 5432 } }
  ) : key => flow if ((flow.source == "alb" && var.access_mode == "public") || contains(keys(local.hosts), flow.source)) && (flow.target == "database" || contains(keys(local.hosts), flow.target)) }
  security_groups = merge({ for key, sg in aws_security_group.host : key => sg.id }, { alb = aws_security_group.alb.id, database = aws_security_group.database.id })
}
resource "aws_vpc_security_group_ingress_rule" "service" {
  for_each                     = local.service_flows
  security_group_id            = local.security_groups[each.value.target]
  referenced_security_group_id = local.security_groups[each.value.source]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}
resource "aws_vpc_security_group_egress_rule" "service" {
  for_each                     = local.service_flows
  security_group_id            = local.security_groups[each.value.source]
  referenced_security_group_id = local.security_groups[each.value.target]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}
resource "aws_vpc_security_group_egress_rule" "https" {
  for_each          = local.hosts
  security_group_id = aws_security_group.host[each.key].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

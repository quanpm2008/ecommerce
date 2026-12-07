data "aws_ami" "pinned" {
  owners = ["099720109477"]
  filter {
    name   = "image-id"
    values = [var.ubuntu_ami_id]
  }
  filter {
    name   = "architecture"
    values = ["x86_64"]
  }
  filter {
    name   = "name"
    values = ["ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*"]
  }
}
locals {
  host_user_data = { for key in keys(local.hosts) : key => templatefile("${path.module}/templates/host-bootstrap.sh.tftpl", {
    host_key          = key
    region            = local.region
    data_volume_id    = contains(keys(local.data_disks), key) ? aws_ebs_volume.data[key].id : ""
    data_mount_path   = contains(keys(local.data_disks), key) ? local.data_disks[key].mount : ""
    cloudwatch_config = jsonencode(local.cloudwatch_config)
  }) }
}
resource "aws_instance" "host" {
  for_each                    = local.hosts
  ami                         = data.aws_ami.pinned.id
  instance_type               = each.value.instance_type
  subnet_id                   = aws_subnet.public["one"].id
  private_ip                  = each.value.private_ip
  associate_public_ip_address = false
  vpc_security_group_ids      = [aws_security_group.host[each.key].id]
  iam_instance_profile        = aws_iam_instance_profile.host[each.key].name
  user_data_replace_on_change = true
  user_data                   = local.host_user_data[each.key]
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }
  credit_specification {
    cpu_credits = "standard"
  }
  root_block_device {
    volume_type           = "gp3"
    volume_size           = each.value.root_gib
    encrypted             = true
    delete_on_termination = true
  }
  tags       = { Name = "${local.name}-${each.key}", Host = each.key, ImageRelease = var.image_release }
  depends_on = [aws_route.internet, aws_route_table_association.public, aws_vpc_security_group_egress_rule.https, aws_iam_role_policy.runtime]
  lifecycle {
    precondition {
      condition     = length(local.host_user_data[each.key]) <= 16384
      error_message = "EC2 user-data exceeds 16 KiB; split bootstrap assets before deployment."
    }
  }
}
resource "aws_eip" "host" {
  for_each = local.hosts
  domain   = "vpc"
  tags     = { Name = "${local.name}-${each.key}" }
}
resource "aws_eip_association" "host" {
  for_each      = local.hosts
  allocation_id = aws_eip.host[each.key].id
  instance_id   = aws_instance.host[each.key].id
}
resource "aws_volume_attachment" "data" {
  for_each     = { for key, disk in local.data_disks : key => disk if key == "d" }
  device_name  = "/dev/sdf"
  volume_id    = aws_ebs_volume.data[each.key].id
  instance_id  = aws_instance.host[each.key].id
  force_detach = false
}

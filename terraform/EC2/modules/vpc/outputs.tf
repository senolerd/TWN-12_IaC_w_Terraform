output "my_ipv4" {
  value = local.my_ipv4
}

output "podman_server_ip" {
  value = aws_instance.podman_server.public_ip
}

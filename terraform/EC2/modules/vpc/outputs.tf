output "Jenkins Workstation IP to add Security Group" {
  value = local.jenkins_ws
}

output "podman_server_ip" {
  value = aws_instance.podman_server.public_ip
}

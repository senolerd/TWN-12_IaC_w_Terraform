output "Jenkins_Workstation_IP" {
  value = local.jenkins_ws
}

output "podman_server_ip" {
  value = aws_instance.podman_server.public_ip
}

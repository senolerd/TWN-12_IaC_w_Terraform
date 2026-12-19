output "jenkins_workstation_ip" {
  value = "${modules.aws-infra.jenkins_ws_ip} added to SSH access"
}

output "service_addr" {
  value = "http://${modules.aws-infra.podman_server_ip}:8080"
}

output "server_addr" {
  value = module.aws-infra.podman_server_ip
}

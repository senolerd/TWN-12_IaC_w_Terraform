output "jenkins_workstation_ip" {
  value = "${module.infra.jenkins_ws_ip} added to SSH access"
}

output "service_addr" {
  value = "http://${module.infra.podman_server_ip}:8080"
}

output "server_addr" {
  value = module.infra.podman_server_ip
}

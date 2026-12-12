output "jenkins_workstation_ip" {
  value = "${module.vpc.jenkins_ws_ip} added to SSH access"
}

output "service_addr" {
  value = "http://${module.vpc.podman_server_ip}:8080"
}

output "server_addr" {
  value = module.vpc.podman_server_ip
}

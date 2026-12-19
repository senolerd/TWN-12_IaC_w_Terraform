# Java Maven App CI/CD with Terraform — Jenkins, Podman and AWS EC2

A Jenkins pipeline that builds a Spring Boot (Java/Maven) application, packages it as an OCI image with Podman, pushes it to Docker Hub, **provisions its own AWS server with Terraform**, and deploys the new image to that server over SSH. After a successful deployment, the pipeline bumps the application version in `pom.xml` and commits it back to GitHub.

The demo app is not the point. What this repo shows is the provisioning step inside the pipeline: there is no server to prepare by hand and no IP address to copy into a config. Terraform creates the network and the server, its state lives in S3 so every build works on the same infrastructure, and the deploy stage gets the server's address from Terraform's output.

## Technologies used

- **Cloud (AWS):** EC2, VPC (subnets, route tables, internet gateway, security groups), S3
- **Infrastructure as Code:** Terraform (local module, S3 remote state with native locking, AWS provider v6, HTTP provider), EC2 user data
- **Containers:** Podman (Docker-compatible, rootless on the server), Kubernetes-style pod YAML run by a Quadlet `.kube` unit (systemd user service), Docker Hub, Chainguard JRE base image
- **CI/CD:** Jenkins (declarative pipeline + `load`ed Groovy helper script), Git/GitHub
- **Build:** Java 17, Maven, Spring Boot
- **Tooling:** AWS CLI, SSH, Bash, Linux (Ubuntu 24.04)

## Table of contents

- [Architecture](#architecture)
- [Repository layout](#repository-layout)
- [CI/CD pipeline (Jenkins)](#cicd-pipeline-jenkins)
- [Infrastructure (Terraform)](#infrastructure-terraform)
- [Deployment over SSH](#deployment-over-ssh)
- [Getting started](#getting-started)
- [Security notes](#security-notes)
- [Known limitations / next steps](#known-limitations--next-steps)
- [Bootcamp assignment coverage](#bootcamp-assignment-coverage)
- [Credits](#credits)

## Architecture

```
┌────────────────────────────── Jenkins ──────────────────────────────┐
│ init          app version from pom.xml, image name                  │
│ build         version onto index.html, mvn clean package            │
│ image         generate Containerfile, podman build ─────────────────── push ──> Docker Hub
│ provision     terraform init / validate / apply ────────────────────── state ──> S3 bucket
│ test          test pod on :8081, wait for HTTP 200, remove it (SSH) │
│ deploy        link the pod YAML, restart the Quadlet unit (SSH)     │
│ version bump  pom.xml -> next minor ────────────────────────────────── git push [skip ci] ──> GitHub
└──────────┬───────────────────────────────────┬──────────────────────┘
           │ terraform apply                   │ SSH :22 (Jenkins IP only)
           v                                   v
┌───────────────────────── VPC 10.10.0.0/16 ──────────────────────────┐
│ public subnet 10.10.1.0/24  ── route table ──> internet gateway     │
│   EC2 (Ubuntu 24.04), rootless Podman, systemd user unit java-maven │
│     pod java-maven-app :8080   (image from Docker Hub)              │
│                                                                     │
│ private subnet 10.10.2.0/24  (reserved, nothing runs in it yet)     │
└─────────────────────────────────────────────────────────────────────┘

users ──> http://<server public IP>:8080
```

**Design intent:** one pipeline takes the code from a commit to a running pod, including the server it runs on. Provisioning is part of every build, but it is idempotent: the first build creates the VPC and the server, and later builds compare the configuration with the state in S3 and normally change nothing. The pipeline doesn't need to know whether the server already exists.

## Repository layout

| Path | Purpose |
|---|---|
| `src/`, `pom.xml` | The Spring Boot application and its Maven build |
| `Jenkinsfile` | Declarative pipeline: stage order and all settings (image, registry, AWS region, instance type, server image, state bucket, credential IDs) |
| `utils.groovy` | Pipeline step logic, loaded with `load` from the `Jenkinsfile` |
| `terraform/` | Terraform root module: providers, S3 backend, input variables, outputs |
| `terraform/modules/infra/` | Local module with the network, the security group and the EC2 instance |

## CI/CD pipeline (Jenkins)

The `Jenkinsfile` holds the order of the stages and the settings. The step logic lives in [`utils.groovy`](utils.groovy), which is loaded with `load` in the `init` stage. It is not a Jenkins Shared Library: those are for code reused across many repos, and these steps belong only to this project, so they are versioned together with it.

| # | Stage | Function | What it does |
|---|---|---|---|
| 1 | `init` | `__init__()` | Reads the version from `pom.xml` with `mvn help:evaluate` and sets the image name and the test pod name |
| 2 | `Java Maven code build` | `buildMvn()` | Writes the version and image name onto the start page (`index.html`), then `mvn clean package`, which produces the executable Spring Boot JAR |
| 3 | `OCI Image Build and Push` | `buildAndPushOCIImage()` | Generates the `Containerfile`, pulls the current base image, builds the image with the base image's digest as a label, pushes it to Docker Hub and generates the pod YAML for this image |
| 4 | `AWS Deploy VPC Infra and EC2 Instance` | `iacDeploy()` | Makes sure the state bucket exists, runs `terraform init`, `validate` and `apply`, then reads the server's IP from the Terraform output |
| 5 | `Deploying Application` | `testApplication()`, `deployApplication()` | Waits for the server, pulls the new image and tests it in a second pod on port 8081. Only if it answers, gives the image its version tag (`:<app version>`), switches the Quadlet unit to the new pod YAML and restarts it. If the restart fails, switches back to the previous YAML and fails the build |
| 6 | `Version Bump` | `versionBump()` | Sets the next minor version in `pom.xml`, commits it and pushes it to the branch the build came from |

**Traceable image tags.** Images are tagged `<app version>-<short commit>-bid_<build ID>`, for example `1.6.0-b5c835e-bid_42`. A running container can be traced back to its source commit and to the Jenkins build that made it. The same version and image name are written onto the app's start page during the build, so the browser shows which build is serving. The image also carries the standard OCI labels (`title`, `version` from `pom.xml`, `revision` with the commit, `created`, `authors`, `vendor`). Setting them matters, because labels are inherited through `FROM`. Without them, the app image would keep the base image's labels and describe itself as Chainguard's JRE. `source` and `url` are set to empty values for the same reason: otherwise the image would point to Chainguard's repository as its source code.

**A version tag only for images that passed.** Every build pushes its image before it is tested, and a failed build doesn't bump the version. So one version can end up with several images, for example `1.47.0-51c0441-bid_273` (failed) and `1.47.0-56bfbd7-bid_274` (passed). After the test on the server passes, the pipeline adds a second tag, the plain version (`java-maven-app:1.47.0`), to the same image and pushes it. A tag is only a name that points to a digest, so nothing is rebuilt and nothing new is uploaded except that name. The image that gets the version tag is the exact image that was tested. The pod YAML refers to this version tag.

**Cleanup on Jenkins, whatever the result.** The images stay on the Jenkins host until the build ends, because the version tag is added there after the test. A `post { always { … } }` block then removes both tags and prunes dangling images, whether the build passed or failed. `podman image rm -i` ignores names that don't exist, because a build that failed before the test never got a version tag.

**Generated Containerfile.** The JAR's file name changes with every version, so the `Containerfile` is written during the build with the current name and is not kept in the repo. The base image's entrypoint is already `java`, which is why its `CMD` is only `["-jar", "<file>.jar"]`.

**A fresh base image, recorded in every app image.** The base image is `cgr.dev/chainguard/jre:latest`, and it is pulled explicitly before every build. Without that pull, `podman build` would keep using whatever copy is cached on the Jenkins host, and the app would stop getting Chainguard's security fixes without anyone noticing. Freshness has a cost: `latest` moves, so the same commit built on two different days gets two different bases. To keep that traceable, the pipeline reads the digest the pull resolved to (`podman image inspect --format '{{.Digest}}'`) and writes it into the app image as standard OCI labels:

```
org.opencontainers.image.base.name   = cgr.dev/chainguard/jre:latest
org.opencontainers.image.base.digest = sha256:<digest of the amd64 base image>
```

`latest` points to a multi-arch index, which lists one image per CPU architecture. The label records the digest of the amd64 image podman actually built on, not the index digest, because only the amd64 one names one exact set of layers. Podman picks the architecture from the Jenkins host, which is amd64 like the `t3.micro` server. A base image update that breaks the app's start is caught by the test pod before the live pod is replaced (see [Deployment over SSH](#deployment-over-ssh)).

**Version bump comes last.** It runs only when every earlier stage has succeeded, so a failed build doesn't use up a version number. `build-helper:parse-version` and `versions:set` turn `1.6.0` into `1.7.0`. Jenkins checks out a commit rather than a branch (detached HEAD), so the push names its target explicitly: `git push origin HEAD:<branch>`.

**Avoiding a build loop.** The pipeline pushes to the same repo it builds from, so its own commit could trigger the next build. The commit message carries `[skip ci]`, but that is only a convention: Jenkins doesn't act on it by itself. The job has to be configured to ignore those commits (see [Getting started](#getting-started)).

## Infrastructure (Terraform)

`terraform/` calls one local module, `infra`, that creates:

| Resource | Details |
|---|---|
| VPC | `10.10.0.0/16`, DNS hostnames enabled |
| Public subnet | `10.10.1.0/24` in the region's `a` zone, gives instances a public IP, routed to the internet gateway |
| Private subnet | `10.10.2.0/24` in the region's `a` zone, no internet route, not used yet |
| Security group | Inbound 8080 and 443 from anywhere, 22 only from the Jenkins host's public IP. All outbound traffic is allowed |
| EC2 instance | Latest Ubuntu 24.04 image from Canonical, `t3.micro`, Podman installed at first boot |

**Remote state, configured by the pipeline.** A Jenkins workspace can be wiped at any time. If the state file were lost with it, the next build would create a second VPC and server. That's why the state is in S3. The `backend "s3"` block in [`providers.tf`](terraform/providers.tf) is empty on purpose: backend blocks can't use Terraform variables, so the bucket, key and region are passed to `terraform init` with `-backend-config`. The `Jenkinsfile` stays the one place where these settings are defined.

**The state bucket is created outside Terraform.** Terraform needs the bucket before it can store any state, so it can't create it in the same configuration. The pipeline runs `aws s3 mb` first. Bucket names are unique across all of AWS, so the region is part of the name (`terraform-states-<region>-<suffix>`), and each region gets its own bucket. The state key is named after the project (`java-maven-app.tfstate`). `bucket_check()` reads the command's output instead of trusting it blindly. `make_bucket: <name>` (a new bucket, or one you already own in `us-east-1`) and `BucketAlreadyOwnedByYou` (one you already own in another region) let the build go on. Anything else stops the build with the CLI's own message: the name is taken by another AWS account, permissions are missing, or there are no credentials. This way the build fails at the real cause, not later at `terraform init`.

**State locking.** `terraform init` also gets `use_lockfile=true`. While Terraform works, it keeps a lock object next to the state in S3 (`java-maven-app.tfstate.tflock`), and a second run has to wait. The job also uses `disableConcurrentBuilds()`, so two builds of it never run at once. The lock covers what that option can't: a `terraform apply` or `destroy` from a laptop while a build is running.

**SSH opens itself only for Jenkins.** The `http` data source asks `icanhazip.com` for the public IP of the machine running Terraform, and the security group allows port 22 only from that address (`/32`). If the Jenkins host gets a new IP, the next build updates the rule before the deploy stage needs SSH. The rule always follows whoever ran `apply` last, so applying from a laptop moves SSH access to the laptop until the next build.

**First boot.** The instance's user data installs Podman and runs `loginctl enable-linger` for the `ubuntu` user. The containers are rootless, which means they belong to that user's session. Without lingering, systemd can end that session when the pipeline's SSH connection closes, and the container would stop with it. Lingering also starts the user's systemd instance at boot, which is what starts the app after a reboot (see [Deployment over SSH](#deployment-over-ssh)).

**When the server is replaced.** The Ubuntu release is a pipeline setting: `AWS_AMI_TERM` in the `Jenkinsfile` is the image name pattern that Terraform searches for, and it picks the newest match (`most_recent = true`). An instance's image can't be changed in place, so the server is replaced when the pattern changes, and also when Canonical publishes a newer image for the same release. The pipeline handles both cases without changes, since it reads the IP after every `apply` and deploys again. Switching the running server from Ubuntu 24.04 to 26.04 and back took only a change to this one setting. The cost is that the app's address changes, and it is offline until the new server is ready.

## Deployment over SSH

The deploy stage loads the EC2 private key with `sshagent`, so the key is never written to the workspace. It runs in two steps.

**Test (`testApplication()`):**

1. waits until the server is ready,
2. logs Podman on the server in to Docker Hub, removes any test pod left from an earlier failed build, and pulls the new image,
3. starts the new image in a separate test pod (`test-java-maven-app`) that publishes port 8081, next to the live pod on 8080,
4. requests `http://localhost:8081` on the server once a second, for up to 10 seconds. If it never gets HTTP 200, the build stops,
5. after a pass, adds the version tag to the image on Jenkins, pushes it, and removes the test pod.

**A failed test pod is kept for investigation.** When the test fails, the pipeline stops and leaves the test pod running, so its logs (`podman logs`) and state can be checked on the server. The next build removes it before it starts a new one.

**Deploy (`deployApplication()`):**

1. writes the Quadlet unit `~/.config/containers/systemd/java-maven.kube` and runs `systemctl --user daemon-reload`,
2. pulls the version tag on the server. Image names are local to each machine: the server has the tested image only under its build tag, so without this pull the restart would have to fetch the new name from Docker Hub after the old pod is already stopped,
3. copies the pod YAML of this build to `~/pod_yamls/` on the server,
4. renames the current symlink `~/.config/containers/systemd/pod.yaml` to `pod.yaml.bak` and creates a new `pod.yaml` pointing at the new manifest,
5. restarts the `java-maven` service and prints its status,
6. after a successful restart, deletes `pod.yaml.bak`.

**Automatic rollback.** If any of steps 3 to 6 fails, the pipeline renames `pod.yaml.bak` back to `pod.yaml`, restarts the service with the previous version, and then fails the build, so the version is not bumped. This was tested by breaking a deploy on purpose: the previous version came back and the build turned red. The backup is deleted after every successful deploy. Otherwise a deploy that fails before the backup step (for example while copying the YAML) would find an old backup and go back two versions instead of one.

**The pod is a systemd service (Quadlet).** Quadlet is Podman's systemd generator. On `daemon-reload` it turns `java-maven.kube` into `java-maven.service`, which starts the pod with `podman kube play --replace` and removes it with `podman kube down` when it stops. The unit is `WantedBy=default.target`, and the `ubuntu` user's systemd instance starts at boot because of lingering, so the app comes back after a reboot without anyone logging in. The unit always reads the same path, `pod.yaml`. A deploy only moves that symlink to the new manifest and restarts the service, so the unit file is the same for every build.

**Nothing is replaced until the new version has proven itself.** Restarting the service removes the old pod first, so everything that can fail is done before it: the pull, and a real start of the new image on another port. A missing image, a registry problem, or an app that doesn't start or doesn't answer stops the pipeline while the old version is still serving. The switch then uses an image that is already on the server, under the name the pod YAML asks for. The check runs on the server itself, so port 8081 doesn't have to be opened in the security group.

**A pod YAML instead of `podman run`.** The deployment is described in a file, and the server is told to match it. The first version of this stage removed the old container and typed out a new `podman run` command over SSH, so the port, the name and the image existed only as command-line flags. Now they are in a Kubernetes `Pod` manifest that Podman understands natively, so the server needs no extra tool. Docker Compose follows the same idea, but on a Podman server it would need a separate Compose tool installed.

**One manifest per build.** The image tag changes with every version and `kube play` doesn't fill in variables, so the pipeline writes the manifest itself, the same way it writes the `Containerfile`. The file is named after the version, commit and build, for example `app-pod-1.6.0-b5c835e-bid_42.yaml`, and earlier ones stay on the server. That leaves a history of what was deployed, and a manual way back to any earlier version, beyond the automatic one-step rollback: every manifest uses the same pod name, so pointing the symlink at an older file and restarting the service brings that version back:

```bash
ln -sf ~/pod_yamls/app-pod-<version>-<commit>-bid_<build ID>.yaml ~/.config/containers/systemd/pod.yaml
systemctl --user restart java-maven
```

**Waiting for the real condition instead of sleeping.** `terraform apply` returns when AWS reports the instance as running, but at that point SSH may not answer yet and user data is still installing packages. The first version of this stage slept for 90 seconds: too long for a server that already exists, and not guaranteed to be enough for a new one. The second version polled SSH, but SSH comes up before Podman is installed. The current loop runs `podman -v` over SSH until it succeeds, which checks the network, the key and the Podman installation at once. On an existing server it passes on the first try. The loop gives up after a fixed number of tries and fails the build, so a wrong key, a wrong IP or a failed Podman installation can't keep the build waiting forever. SSH's own error messages stay in the log, so each failed try shows why it failed: a timeout while the server boots, a refused connection before SSH is up, or a missing `podman` while user data is still installing it. The counter uses POSIX arithmetic (`t1=$((t1 + 1))`), because Jenkins runs `sh` steps with `/bin/sh`, which isn't bash on every system.

**Host keys.** The first connection uses `StrictHostKeyChecking=accept-new`: an unknown server is accepted and remembered, but a server whose key has changed is refused. The earlier `StrictHostKeyChecking=no` would have connected in both cases.

## Getting started

**On the Jenkins agent:** Podman, Terraform (1.10 or newer, for S3 state locking), AWS CLI, Git, an SSH client and JDK 17.

**In Jenkins:** the Pipeline, Git, Credentials Binding and SSH Agent plugins, and a Maven installation named `Maven` in the global tool configuration.

**In AWS:** an EC2 key pair named `devops-key` in the region set in `REGION` (`us-east-1`). Terraform refers to it by name and doesn't create it, so the private key never ends up in the Terraform state.

1. **Create the Jenkins credentials:**

   | Credential ID | Type | Purpose |
   |---|---|---|
   | `docker-twn-12-pat-rw` | Username with password: Docker Hub username + read/write access token | Push from Jenkins, pull on the server |
   | `aws-jenkins-access-key` | Username with password: access key ID + secret access key | Terraform and AWS CLI. The identity needs rights on EC2/VPC and on the state bucket |
   | `ubuntu-devops-priv-twn12` | SSH username with private key: the private half of `devops-key` | SSH to the server |
   | `devops-key-private` | SSH username with private key: a key with write access to the GitHub repo | Push the version bump |

2. **Edit the `environment` block of the `Jenkinsfile`.** `S3_BACKEND_BUCKET` must be changed, because bucket names are globally unique. Check the credential IDs, `EC2_KEY_PAIR_NAME`, `INSTANCE_TYPE`, `AWS_AMI_TERM` and the commit identity too. If you change `REGION`, import or create the key pair in that region. The subnets follow the region on their own, and the pipeline creates the state bucket for the new region itself.

3. **Create a Pipeline job** with *Pipeline script from SCM*, using the repo's **SSH** URL (the version bump pushes with an SSH key). If the job is triggered by *Poll SCM*, add the *Polling ignores commits with certain messages* behaviour with `(?s).*\[skip ci\].*`.

4. **Run the job.** The last stage prints the app's address:

   ```
   server is ready at http://<server public IP>:8080
   ```

**Teardown.** The pipeline has no destroy stage. With AWS credentials set in your shell, and the same values as in the `Jenkinsfile`:

```bash
cd terraform

terraform init \
  -backend-config="bucket=<S3_BACKEND_BUCKET>" \
  -backend-config="key=java-maven-app.tfstate" \
  -backend-config="region=us-east-1" \
  -backend-config="use_lockfile=true"

terraform destroy \
  -var="project_name=java-maven-app" \
  -var="region=us-east-1" \
  -var="keypair_name=devops-key" \
  -var="instance_type=t3.micro" \
  -var="aws_ami_term=ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*"
```

The state bucket is not managed by Terraform, so it stays. Delete it separately, and only after `destroy` has finished.

## Security notes

- SSH is open only to the Jenkins host's public IP, not to the internet.
- All secrets are Jenkins credentials, exposed only inside `withCredentials` and `sshagent` blocks. Nothing secret is in the repo.
- Commands that use passwords are written in single-quoted Groovy strings, so the shell fills in the values. With double quotes, Groovy would put the secret into the command text itself.
- The Docker Hub token never appears on a command line, where any user on the machine could see it with `ps`. It goes to `podman login --password-stdin` through a pipe from `echo`, which is a shell builtin and doesn't start a process of its own. For the login on the server, the pipe runs on Jenkins and `ssh` forwards it as the remote command's stdin: `echo <token> | ssh <server> podman login … --password-stdin`. Putting the `echo` inside the remote command would send the token to the server as part of the command text.
- The EC2 private key is not managed by Terraform, so it is not in the state file.
- Podman runs rootless on the server: the container runs under the `ubuntu` user, not under a root daemon.
- The app image uses Chainguard's minimal JRE base image, which runs as a non-root user by default.

## Known limitations / next steps

**Pipeline**

- **Short downtime on every deployment:** restarting the service stops the old pod before the new one starts, because both need port 8080. Avoiding it would take a second port and a reverse proxy in front.
- **Nothing checks the live pod after the switch:** the test pod proves the image works, but the live pod differs from it. It is generated by another function, uses the version tag instead of the build tag, publishes port 8080 instead of 8081, and is started by the Quadlet unit instead of directly. After the restart, only `systemctl status` is checked. That shows the unit is active, not that the app answers on 8080. A mistake in the live pod's YAML, or an app that crashes a few seconds after starting, would leave a green build and no rollback.
- **The automatic rollback goes back one version only:** it restores the version that was live just before the deploy, even if that one has problems too. The first deploy on a new server has nothing to go back to. Going further back is done by hand.
- **The version tag is added before the deploy:** if the deploy step fails and rolls back, `:<version>` already exists on Docker Hub for a version that never went live. Because the version isn't bumped, the next build of the same version moves that tag to its own image.
- **The test is shallow:** it only waits for HTTP 200 on `/`, for at most 10 seconds. A slower start counts as a failure.
- **No automated tests:** the Maven build would run them, but the demo app has none.

**Infrastructure**

- **Changing `REGION` still needs one manual step:** EC2 key pairs belong to one region, so `devops-key` has to exist in the new region too. The subnets assume the region has an `a` zone. Zone letters are mapped per AWS account, and in a few regions an account may not have one. The `aws_availability_zones` data source would pick a zone that exists.
- **The bucket check reads CLI text.** `bucket_check()` matches strings in the AWS CLI output, which can change between CLI versions. Checking the exit code, or asking first with `aws s3api head-bucket`, would be sturdier. The bucket also has no versioning, so a damaged state file can't be rolled back.
- **Nothing is cleaned up on the server:** old images and manifests stay. That makes a rollback possible, but the disk fills up slowly.
- **Plain HTTP on a changing IP:** port 443 is open but nothing listens on it yet. An Elastic IP, a DNS name and a reverse proxy with TLS would be the next step.
- **Unpinned versions:** the base image follows `:latest` on purpose, to get security fixes. Each app image records which base it used, but a build can't be reproduced exactly: building the same commit again may give a different base. Nothing scans the images for known vulnerabilities (CVEs) yet, so a fresh base is the only protection. The provider lock file (`.terraform.lock.hcl`) is not committed either, so two `terraform init` runs can pick different provider versions.
- **One module for everything:** `modules/infra` holds the network, the security group and the instance together. Splitting it into a network and a server module would make the network reusable for other servers.

**Credentials**

- **The server gets the read/write Docker Hub token,** although it only pulls, and neither Jenkins nor the server logs out afterwards. A separate read-only token would be enough for the server.
- **Long-lived AWS access key:** an instance profile or OIDC federation would remove the static key.

## Bootcamp assignment coverage

This is the Module 12 (Infrastructure as Code with Terraform) demo project *Complete CI/CD with Terraform*.

| Requirement | Where it is |
|---|---|
| Create an SSH key pair | Prepared before the pipeline, used by name (`EC2_KEY_PAIR_NAME`). The private key is a Jenkins credential |
| Install Terraform in Jenkins | Prepared before the pipeline as part of the Jenkins setup (see [Getting started](#getting-started)) |
| Terraform configuration in the app's repo | [`terraform/`](terraform) |
| "Provision" step in the `Jenkinsfile` | Stage 4, `iacDeploy()` |
| CI: build the Java Maven artifact | Stage 2, `buildMvn()` |
| CI: build and push the image to Docker Hub | Stage 3, `buildAndPushOCIImage()`, with Podman instead of Docker |
| CD: provision EC2 with Terraform | Stage 4, `iacDeploy()` |
| CD: deploy the new version with Docker Compose | Stage 5, `deployApplication()`. **Different tool, same idea:** the app is described in a pod YAML that is copied to the server and run by a Quadlet unit (`podman kube play --replace` under systemd). It does the job of the Compose file, in the format Podman supports natively (see [Deployment over SSH](#deployment-over-ssh)) |

Beyond the assignment: automatic version bump with a commit back to GitHub, remote state with locking configured from the pipeline, a test pod before every switch, the app as a systemd service that survives reboots, and an SSH rule that follows the Jenkins host's IP.

## Credits

- The application is a generic Spring Boot boilerplate. It exists only to give the pipeline something to build.
- The pipeline, Groovy helper script and Terraform configuration are my own work, built for the Terraform module of the [TechWorld with Nana DevOps Bootcamp](https://www.techworld-with-nana.com/devops-bootcamp).

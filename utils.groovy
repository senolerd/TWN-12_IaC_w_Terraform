void __init__() { 
    env.IMAGE_NAME = "${env.PROJECT_NAME}:${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}"
    env.TEST_POD_NAME = "test-${env.PROJECT_NAME}"
    env.INDEX_PATH = "${WORKSPACE}/src/main/resources/static/index.html"
}

void buildMvn() {
    echo '[buildMvn]: Building'
    markVersionOnIndexHtml()
    sh "mvn clean package"
}

String getCurrentVersion() {
    return sh(script:"mvn help:evaluate -Dexpression=project.version -q -DforceStdout", returnStdout: true).trim() - "-SNAPSHOT"
}

void buildAndPushOCIImage() {
    String jarFile = sh(script: "ls target/*.jar", returnStdout: true).trim().split("/")[-1]
    createContainerFile(jarFile)
    
    withCredentials([usernamePassword(credentialsId: env.OCI_REG_CRED_ID, passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) {
        env.OCI_REPO_USER = DOCKER_USER
        env.IMG_REPO_ADDR = "${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}"

        // Refreshing Chainguard JRE:latest / https://images.chainguard.dev/directory/image/jre
        sh 'podman pull ${BASE_IMAGE}'

        String jre_img_dig = sh(script:"podman image inspect ${BASE_IMAGE} --format '{{.Digest}}'", returnStdout: true).trim()
        

        def createdAt = new Date().format("yyyy-MM-dd'T'HH:mm:ss'Z'", TimeZone.getTimeZone('UTC'))

        echo "[buildAndPushOCIImage]: Building image"
        sh """podman build \
                --label org.opencontainers.image.base.name=${BASE_IMAGE}  \
                --label org.opencontainers.image.authors="${PROJECT_NAME} Dev Team" \
                --label org.opencontainers.image.created=${createdAt} \
                --label org.opencontainers.image.title=${PROJECT_NAME} \
                --label org.opencontainers.image.source="" \
                --label org.opencontainers.image.url="" \
                --label org.opencontainers.image.vendor="${PROJECT_NAME} Dev Team" \
                --label org.opencontainers.image.base.digest=${jre_img_dig} \
                --label org.opencontainers.image.revision="${env.GIT_COMMIT.take(7)}" \
                --label org.opencontainers.image.version="${env.APP_VERSION}" \
                -t ${IMG_REPO_ADDR} ."""

        echo "[buildAndPushOCIImage]: logging in to ${env.OCI_REG_ADDR}"
        sh 'echo ${DOCKER_PW} | podman login ${OCI_REG_ADDR} -u ${DOCKER_USER} --password-stdin '

        echo "[buildAndPushOCIImage]: pushing image "
        sh 'podman push ${IMG_REPO_ADDR}'

        // A CVE scan can be added here.
        // A pre-run and curl to port can be added here

        // Post-Build cleaning

        _generatePodResourceYaml()
    }
}

void _generatePodResourceYaml() {
    env.APP_POD_YAML = "app-pod-${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}.yaml"
    writeFile(
        file: env.APP_POD_YAML,
        text: """
            apiVersion: v1
            kind: Pod
            metadata:
              name: ${env.PROJECT_NAME}
              labels:
                app: ${env.PROJECT_NAME}
            spec:
              containers:
                - image: "${OCI_REG_ADDR}/${OCI_REPO_USER}/${PROJECT_NAME}:${env.APP_VERSION}"
                  name: ${env.PROJECT_NAME}
                  ports:
                  - containerPort: 8080
                    hostPort: 8080
            """.stripIndent().trim() + "\n",
        encoding: 'UTF-8'
    )
}

void _generateTestPodResourceYaml() {
    echo "[_generateTestPodResourceYaml]: Generate test deployment pod yaml"
    env.TEST_APP_POD_YAML = "test-app-pod-${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}.yaml"
    writeFile(
        file: env.TEST_APP_POD_YAML,
        text: """
            apiVersion: v1
            kind: Pod
            metadata:
              name: ${env.TEST_POD_NAME}
              labels:
                app: ${env.TEST_POD_NAME}
            spec:
              containers:
                - image: ${env.IMG_REPO_ADDR}
                  name: ${env.TEST_POD_NAME}
                  ports:
                  - containerPort: 8080
                    hostPort: 8081
            """.stripIndent().trim() + "\n",
        encoding: 'UTF-8'
    )
}

void createContainerFile(jarFile) {
    echo "[createContainerFile]: Creating Containerfile"

    writeFile(
        file: 'Containerfile',
        text: """
            FROM ${env.BASE_IMAGE}
            WORKDIR /app
            COPY target/${jarFile} .
            CMD ["-jar", "${jarFile}"]    
            """.stripIndent().trim() + "\n",
        encoding: 'UTF-8'
    )
}

void bucket_check() {
    echo "[bucket_check]: Checking S3 bucket"
        def s3Return = sh(script: "aws s3 mb s3://${S3_BACKEND_BUCKET} --region ${REGION} 2>&1 || true", returnStdout: true ).trim()

        if ( s3Return.contains('BucketAlreadyOwnedByYou') || s3Return.contains("make_bucket: ${S3_BACKEND_BUCKET}") ){
            echo "[bucket_check]: Bucket (${S3_BACKEND_BUCKET}) is exist, it's ok "
        } else {
            echo "[bucket_check]: S3 connection or permission error"
            error(s3Return)
        }
}

void iacDeploy() {
    echo "[iacDeploy]: Creating Infrastructure"
    withCredentials([usernamePassword(credentialsId: env.AWS_CRED_ID , passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        bucket_check()
        dir("terraform"){
            sh """
                terraform -version

                terraform init \
                -backend-config="bucket=${env.S3_BACKEND_BUCKET}" \
                -backend-config="key=${env.S3_BACKEND_KEY}" \
                -backend-config="region=${env.REGION}" \
                -backend-config="use_lockfile=true"

                terraform validate

                terraform apply -auto-approve \
                    -var="project_name=${env.PROJECT_NAME}" \
                    -var="region=${env.REGION}" \
                    -var="keypair_name=${env.EC2_KEY_PAIR_NAME}" \
                    -var="instance_type=${env.INSTANCE_TYPE}" \
                    -var="aws_ami_term=${env.AWS_AMI_TERM}"
            """
            env.EC2_SERVER_IP = sh(script:"terraform output -raw server_addr", returnStdout: true).trim()
        }
    }
}

def _removeTestContainer(){
    echo "[_removeTestContainer]: Test deployment will be removed now."
    sh "ssh ubuntu@${EC2_SERVER_IP} podman pod rm -fi ${env.TEST_POD_NAME}"
}

void testApplication() {
    _generateTestPodResourceYaml()
    echo "Testing new image deployment on EC2 (${EC2_SERVER_IP})"
    
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        withCredentials([usernamePassword(credentialsId: OCI_REG_CRED_ID , passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) {

            echo '[testApplication]: SSH connection test to server'
            sh """
                t1=0
                tmax=60
                until ssh -o BatchMode=yes -o ConnectTimeout=2 -o StrictHostKeyChecking=accept-new ubuntu@${EC2_SERVER_IP} "podman -v"; do
                    echo "[testApplication]: ( \$t1/\$tmax ) Waiting for SSH on ${EC2_SERVER_IP} and being sure podman is installed"
                    sleep 2
                    t1=\$((t1 + 1))
                    if [ "\$t1" -gt "\$tmax" ]; then echo "Jenkins can't connect to deployment server"; exit 1; fi
                done 
            """
            echo "[testApplication]: Server SSH connection OK. Podman installed."
            echo '[testApplication]: Trying to login docker.io'
            sh 'echo ${DOCKER_PW} | ssh ubuntu@${EC2_SERVER_IP} podman login ${OCI_REG_ADDR} -u ${DOCKER_USER} --password-stdin'
            
            _removeTestContainer()

            // Fuse and prepare deployment change of new image existence. 
            // Instant switch to new deployment for success pull. If image is not reachable just break the pipeline
            sh 'ssh ubuntu@${EC2_SERVER_IP} podman pull ${IMG_REPO_ADDR}'
            echo "[testApplication]: New image (${IMG_REPO_ADDR}) pulling is OK"

            sh """
                scp ${TEST_APP_POD_YAML} ubuntu@${EC2_SERVER_IP}:/tmp/
                rm -f ${TEST_APP_POD_YAML}
                ssh ubuntu@${EC2_SERVER_IP} podman kube play --replace /tmp/${TEST_APP_POD_YAML}
            """

            sh """
                ssh ubuntu@$EC2_SERVER_IP '
                    # set +x                     
                    t1=\$(date +%s)
                    patience=10
                    printf "[testApplication]: Waiting for test container"
                    until [ "\$((t1 + patience))" -lt "\$(date +%s)" ]; do
                        ret=\$(curl -s -o /dev/null -m 1 -w "%{http_code}\\n" http://localhost:8081) || true
                        sleep 1
                        if [ "\${ret:-0}" -eq 200 ]; then 
                            echo "connected"
                            break
                        else
                            printf '.'
                        fi
                    done
                    
                    if [ "\${ret:-0}" -ne 200 ]; then 
                        echo "[testApplication]: Test failed: Test image is not answering to test port localhost:8081, pipeline is getting stopped"
                        exit 1
                    fi
                    # set -x
                '
            """
            sh 'ssh ubuntu@${EC2_SERVER_IP} rm -rf /tmp/$TEST_APP_POD_YAML'
            echo "New image deployment is PASSED"
            
            
            // Applying a promotion tag for passed image 
            env.PASSED_IMG = "${OCI_REG_ADDR}/${OCI_REPO_USER}/${PROJECT_NAME}:${env.APP_VERSION}"
            sh """
                podman tag ${IMG_REPO_ADDR} "${PASSED_IMG}"
                podman push "${PASSED_IMG}"
            """

            _removeTestContainer()
        }
    }
}

def _quadletKube() {
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        echo 'Make sure systemd directory exist'
        sh 'ssh ubuntu@${EC2_SERVER_IP} mkdir -p .config/containers/systemd'

        echo "Make sure java-maven.kube file exist"
        String kube_file = 'java-maven.kube'
        writeFile(
            file: kube_file, 
            text: '''\
                [Unit]
                Description=My Java Maven App Pod
                After=network-online.target

                [Kube]
                Yaml=pod.yaml

                [Install]
                WantedBy=default.target
                '''.stripIndent()
        )

        sh "scp ${kube_file} ubuntu@${EC2_SERVER_IP}:.config/containers/systemd/java-maven.kube"

        echo "Reload Daemon"
        sh 'ssh ubuntu@${EC2_SERVER_IP} systemctl --user daemon-reload'
    }
}

void deployApplication() {
    echo 'Deploying application'
    _quadletKube()
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {

        try { // image placement check
            sh "ssh ubuntu@${EC2_SERVER_IP} 'podman pull ${PASSED_IMG}'"
        } catch (err) {
            error("[utils.deployApplication]: Image is not placed on server. Access or server storage error ") 
        }

        try { // Updating for new pod yaml
            sh """
                ssh ubuntu@${EC2_SERVER_IP} 'mkdir -p pod_yamls'
                scp ${env.APP_POD_YAML} ubuntu@${EC2_SERVER_IP}:pod_yamls/

                ssh ubuntu@${EC2_SERVER_IP} 'if [ -L ~/.config/containers/systemd/pod.yaml ]; then mv ~/.config/containers/systemd/pod.yaml ~/.config/containers/systemd/pod.yaml.bak;fi'
                ssh ubuntu@${EC2_SERVER_IP} 'ln -s ~/pod_yamls/${env.APP_POD_YAML} ~/.config/containers/systemd/pod.yaml'
                rm -f ${env.APP_POD_YAML} 
            """
            echo "Restart and Status of java-maven appllication"
            sh '''
                ssh ubuntu@${EC2_SERVER_IP} "systemctl --user restart java-maven"
                ssh ubuntu@${EC2_SERVER_IP} "systemctl --user status java-maven"
                ssh ubuntu@${EC2_SERVER_IP} 'if [ -L ~/.config/containers/systemd/pod.yaml.bak ]; then rm -f ~/.config/containers/systemd/pod.yaml.bak;fi'
            '''

            echo "********* VERSION UPDATE IS SUCCESS ***************"

        } catch (err){
            echo "Rolling back upon update error. Error was ${err}"
            // Rollback to former state on any updating error 
            sh """
                ssh ubuntu@${EC2_SERVER_IP} 'if [ -L ~/.config/containers/systemd/pod.yaml.bak ]; then mv ~/.config/containers/systemd/pod.yaml.bak ~/.config/containers/systemd/pod.yaml;fi'
            """
            sh '''
                ssh ubuntu@${EC2_SERVER_IP} "systemctl --user restart java-maven"
                ssh ubuntu@${EC2_SERVER_IP} "systemctl --user status java-maven"
            '''
            error("********* VERSION UPDATE HAS ERROR ***************")
        }
    }
}

void versionBump() {

    sh """
        # Update version
        mvn build-helper:parse-version versions:set \\
            -DnewVersion='\${parsedVersion.majorVersion}.\${parsedVersion.nextMinorVersion}.0' \\
            -q versions:commit

        git config --local user.name "${GIT_COMMITTER_USER}"
        git config --local user.email "${GIT_COMMITTER_EMAIL}"
        git add pom.xml
        git commit -m "Version bump ${GIT_SKIP_SIGN}"
    """

    sshagent(credentials: [GIT_SSH_PRIV_KEY_ID]) {
        sh "git push origin HEAD:${GIT_BRANCH.replaceFirst('^origin/', '')}"
   }

   echo "Server is ready at http://${env.EC2_SERVER_IP}:8080"
}

void markVersionOnIndexHtml() {
    echo "Marking frontpage with version"
    String content = readFile(env.INDEX_PATH)
    content =  content.replace('version', "Version ${env.APP_VERSION} / ${env.IMAGE_NAME}" )
    writeFile(file: env.INDEX_PATH, text: content)
}

void cleanUpJenkins(){
    echo "[cleanUpJenkins]: Cleaning up"
    sh """
        project_images=\$(podman images --format '{{.Repository}}:{{.Tag}}' --filter label=org.opencontainers.image.title=${PROJECT_NAME})
        if [ -n "\$project_images" ]; then
             podman rmi -i \$project_images
        fi
        podman image prune -f
    """
        // podman images --format '{{.Repository}}:{{.Tag}}' --filter label=org.opencontainers.image.title=${PROJECT_NAME} | xargs podman rmi -i 
}

return this

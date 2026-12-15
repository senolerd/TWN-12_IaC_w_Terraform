void buildMvn() {
    echo '[buildMvn]: Building'
    sh "mvn clean package"
}

void buildAndPushOCIImage() {
    echo "[buildMvn]: Engine version check"
    sh "$CTR_ENG -v" 
    
    String jarFile = sh(script: "ls target/*.jar", returnStdout: true).trim().split("/")[-1]
    createContainerFile(jarFile)
    
    withCredentials([usernamePassword(credentialsId: env.OCI_REG_CRED_ID, passwordVariable: 'PASS', usernameVariable: 'USER')]) {
        
        env.IMG_REPO_ADDR = "${OCI_REG_ADDR}/${USER}/${IMAGE_NAME}"


        echo "[buildAndPushOCIImage]: Building image"
        sh '${CTR_ENG} build -t ${IMG_REPO_ADDR} .'

        echo "[buildAndPushOCIImage]: logging in to ${env.OCI_REG_ADDR}"
        sh '${CTR_ENG} login $OCI_REG_ADDR -u ${USER} -p ${PASS}'

        echo "[buildAndPushOCIImage]: pushing image "
        sh '${CTR_ENG} push ${IMG_REPO_ADDR}'

        // A CVE scan can be added here.
        // A pre-run and curl to port can be added here

        // Post-Build cleaning
        sh '${CTR_ENG} image rm ${IMG_REPO_ADDR}'
        sh '${CTR_ENG} image prune -f'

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
              name: ${env.PROJECT_NAME}-pod
              labels:
                app: ${env.PROJECT_NAME}-pod
            spec:
              containers:
                - image: ${env.IMG_REPO_ADDR}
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
              name: test-${env.PROJECT_NAME}-test-pod
              labels:
                app: test-${env.PROJECT_NAME}-test-pod
            spec:
              containers:
                - image: ${env.IMG_REPO_ADDR}
                  name: test-${env.PROJECT_NAME}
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

void iacDeploy() {
    echo "[createContainerFile]: Creating Infrastructure"
    withCredentials([usernamePassword(credentialsId: env.AWS_CRED_ID , passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        sh 'aws s3 mb s3://${S3_BACKEND_BUCKET} --region ${REGION}'
        dir("terraform/EC2"){
            sh("""
                echo "Terraform init"
                terraform init \
                  -backend-config="bucket=${env.S3_BACKEND_BUCKET}" \
                  -backend-config="key=${env.S3_BACKEND_KEY}" \
                  -backend-config="region=${env.REGION}"

                echo "Terraform validate"
                terraform validate

                echo "Terraform apply"
  
                terraform apply -auto-approve \
                    -var="project_name=${env.PROJECT_NAME}" \
                    -var="region=${env.REGION}" \
                    -var="keypair_name=${env.EC2_KEY_PAIR_NAME}" \
                    -var="instance_type=${env.INSTANCE_TYPE}" \
                    -var="aws_ami_term=${env.AWS_AMI_TERM}"
            """)
            env.EC2_SERVER_IP = sh(script:"terraform output -raw server_addr", returnStdout: true).trim()
        }
    }
}














void testApplication() {
    _generateTestPodResourceYaml()
    echo 'Testing new image deployment'
    
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        withCredentials([usernamePassword(credentialsId: OCI_REG_CRED_ID , passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) {

            echo '[testApplication]: SSH connection test to server'
            sh '''
                until ssh -o BatchMode=yes -o ConnectTimeout=2 -o StrictHostKeyChecking=accept-new ubuntu@${EC2_SERVER_IP} "podman -v" 2>/dev/null; do
                    echo "[testApplication]: Waiting for SSH on ${EC2_SERVER_IP} and being sure podman is installed"
                    sleep 2
                done 
            '''
            echo "[testApplication]: Server SSH connection OK. Podman installed."
            echo '[testApplication]: Trying to login docker.io'
            sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} login ${OCI_REG_ADDR} -u $DOCKER_USER -p $DOCKER_PW '
            
            // Fuse and prepare deployment change of new image existence. 
            // Instant switch to new deployment for success pull. If image is not reachable just break the pipeline
            sh 'ssh ubuntu@${EC2_SERVER_IP} podman pull ${IMG_REPO_ADDR}'
            echo "[testApplication]: New image (${IMG_REPO_ADDR}) pull is OK"

            sh """
                scp ${TEST_APP_POD_YAML} ubuntu@${EC2_SERVER_IP}:/tmp/
                ssh ubuntu@${EC2_SERVER_IP} podman kube play --replace /tmp/${TEST_APP_POD_YAML}
            """


            sh '''
                ssh ubuntu@${EC2_SERVER_IP '                            
                    t1=$(date +%s)
                    patience=10
                    printf '[testApplication]: Waiting for test container'
                    until [ "$((t1 + patience))" -lt "$(date +%s)" ]; do
                        ret=$(curl -s -o /dev/null -m 1 -w "%{http_code}\\n" http://localhost:8081) || true
                        sleep 1
                        if [ "${ret:-0}" -eq 200 ]; then 
                            echo "connected"
                            break
                        else
                            printf '.'
                        fi
                    done
                    
                    if [ "${ret:-0}" -ne 200 ]; then 
                        echo "[testApplication]: Test failed: Test image is not answering to test port localhost:8081, pipeline is getting stopped"
                        exit 1
                    else 
                        echo "OKOKOK"
                    fi
                    '
            '''





            // sh '''
            //     t1=$(date +%s)
            //     patience=10
            //     printf  '[testApplication]: Waiting for test container'
            //     until [ "$((t1 + patience))" -lt "$(date +%s)" ]; do
            //         ret=$(curl -s -o /dev/null -m 1 -w "%{http_code}\\n" http://localhost:8081)
            //         sleep 1
            //         if [ "$ret" -eq 200 ]; then 
            //             echo "connected"
            //             break
            //         else
            //             printf '.'
            //         fi
            //     done
                
            //     if [ "$ret" -ne 200 ]; then 
            //         echo "[testApplication]: Test failed: Test image is not answering to test port localhost:8081, pipeline is getting stopped"
            //         exit 1
            //     else 
            //         echo "OKOKOK"
            //     fi
            // '''



        }
    }
}


























void deployApplication() {
    echo 'Deploying application'
    
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        withCredentials([usernamePassword(credentialsId: OCI_REG_CRED_ID , passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) {

            // echo '[deployApplication]: SSH connection test to server'
            // sh '''
            //     until ssh -o BatchMode=yes -o ConnectTimeout=2 -o StrictHostKeyChecking=accept-new ubuntu@${EC2_SERVER_IP} "podman -v" 2>/dev/null; do
            //         echo "Waiting for SSH on ${EC2_SERVER_IP} and being sure podman is installed"
            //         sleep 2
            //     done 
            // '''
            // echo "Server SSH connection OK. Podman installed."
            // echo '[deployApplication]: Trying to login docker.io'
            // sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} login ${OCI_REG_ADDR} -u $DOCKER_USER -p $DOCKER_PW '
            
            // Fuse and prepare deployment change of new image existence. 
            // Instant switch to new deployment for success pull. If image is not reachable just break the pipeline
            // sh 'ssh ubuntu@${EC2_SERVER_IP} podman pull ${IMG_REPO_ADDR}'
            // echo "New image (${IMG_REPO_ADDR}) pull is OK"

            sh """
                ssh ubuntu@${EC2_SERVER_IP} mkdir pod_yamls > /dev/null 2>&1|| true
                scp ${env.APP_POD_YAML} ubuntu@${EC2_SERVER_IP}:pod_yamls/
                ssh ubuntu@${EC2_SERVER_IP} podman kube play --replace pod_yamls/${env.APP_POD_YAML}
            """
        }
    }
}

void versionBump() {

    sh '''
        mvn build-helper:parse-version versions:set \
            -DnewVersion='${parsedVersion.majorVersion}.${parsedVersion.nextMinorVersion}.0' \
            -q versions:commit

        git config --local user.name "${GIT_COMMITTER_USER}"
        git config --local user.email "${GIT_COMMITTER_EMAIL}"
        git add pom.xml
        git commit -m "Version bump ${GIT_SKIP_SIGN}"
    '''

    sshagent(credentials: [GIT_SSH_PRIV_KEY_ID]) {
        sh "git push origin HEAD:${GIT_BRANCH.replaceFirst('^origin/', '')}"
   }

   echo "server is ready at http://${env.EC2_SERVER_IP}:8080"
}






return this

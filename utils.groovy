def buildMvn() {
    echo '[buildMvn]: Building'
    sh "mvn clean package"
}

def buildAndPushOCIImage() {
    echo "[buildMvn]: Engine version check"
    sh "$CTR_ENG -v" 
    
    String jarFile = sh(script: "ls target/*.jar", returnStdout: true).trim().split("/")[-1]
    createContainerFile(jarFile)
    
    withCredentials([usernamePassword(credentialsId: env.OCI_REG_CRED_ID, passwordVariable: 'PASS', usernameVariable: 'USER')]) {

        echo "[buildAndPushOCIImage]: Building image"
        sh '${CTR_ENG} build -t ${OCI_REG_ADDR}/${USER}/${IMAGE_NAME} .'

        echo "[buildAndPushOCIImage]: logging in to ${env.OCI_REG_ADDR}"
        sh '${CTR_ENG} login $OCI_REG_ADDR -u ${USER} -p ${PASS}'

        echo "[buildAndPushOCIImage]: pushing image "
        sh '${CTR_ENG} push ${OCI_REG_ADDR}/${USER}/${IMAGE_NAME}'

        // Post-Build cleaning
        sh '${CTR_ENG} image rm ${OCI_REG_ADDR}/${USER}/${IMAGE_NAME}'
        sh '${CTR_ENG} image prune -f'
        
        _generatePodResourceYaml(user= USER)
    }
}

def createContainerFile(jarFile) {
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

def iacDeploy() {
    echo "[createContainerFile]: Creating Infrastructure"
    withCredentials([usernamePassword(credentialsId: env.AWS_CRED_ID , passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        sh 'aws s3 mb s3://${S3_BACKEND_BUCKET} --region ${REGION}'
        dir("terraform/EC2"){
            sh("""
                terraform init \
                  -backend-config="bucket=${env.S3_BACKEND_BUCKET}" \
                  -backend-config="key=${env.S3_BACKEND_KEY}" \
                  -backend-config="region=${env.REGION}"

                terraform validate
                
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

def deployApplication() {
    echo 'Deploying application'
    
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        withCredentials([usernamePassword(credentialsId: OCI_REG_CRED_ID , passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) {

            echo '[deployApplication]: SSH connection test to server'
            sh '''
                until ssh -o BatchMode=yes -o ConnectTimeout=2 -o StrictHostKeyChecking=accept-new ubuntu@${EC2_SERVER_IP} "podman -v" 2>/dev/null; do
                    echo "Waiting for SSH on ${EC2_SERVER_IP} and being sure podman is installed"
                    sleep 2
                done 
            '''
            echo "Server SSH connection OK. Podman installed."
            echo '[deployApplication]: Trying to login docker.io'
            sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} login ${OCI_REG_ADDR} -u $DOCKER_USER -p $DOCKER_PW '


            sh """
                ssh ubuntu@${EC2_SERVER_IP} mkdir pod_yamls || true
                scp app-pod-${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}.yaml ubuntu@${EC2_SERVER_IP}:pod_yamls/
                ssh ubuntu@${EC2_SERVER_IP} podman kube play --replace pod_yamls/app-pod-${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}.yaml
            """

        
        
// standalone pod deployment            
            // echo '[deployApplication]: Pulling new image to host'
            // sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} pull ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}'

            // echo '[deployApplication]: Checking ${CTR_ENG} whether is there running app, if so delete first, then run new version'
            // sh '''
            //     ssh ubuntu@${EC2_SERVER_IP} "
            //         ${CTR_ENG} rm -f ${PROJECT_NAME} > /dev/null 2>&1 || true
            //         ${CTR_ENG} run -d -p 8080:8080 --name ${PROJECT_NAME} ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}
            //     "
            // '''
        }
    }
}

def versionBump() {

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

void _generatePodResourceYaml(String user) {
    writeFile(
        file: "app-pod-${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}.yaml", 
        text: """
            apiVersion: v1
            kind: Pod
            metadata:
            labels:
                app: ${env.PROJECT_NAME}-pod
                name: ${env.PROJECT_NAME}-pod
            spec:
                containers:
                - image: ${OCI_REG_ADDR}/${user}/${env.PROJECT_NAME}:${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-bid_${env.BUILD_ID}
                    name: ${env.PROJECT_NAME}
                    ports:
                    - containerPort: 8080
                      hostPort: 8080
                    securityContext:
                      runAsNonRoot: true  
            """.stripIndent().trim() + "\n",
        encoding: 'UTF-8'

    )
}

return this

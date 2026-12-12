def buildMvn() {
    echo '[buildMvn]: Building'
    sh "mvn clean package" 
}

def buildAndPushOCIImage(){
    echo "[buildMvn]: Runtime check"
    sh "$CONTAINER_RUNTIME -v" 
    
    String jarFile = sh(script: "ls target/*.jar", returnStdout: true).trim().split("/")[-1]
    createContainerFile(jarFile)
    
    withCredentials([usernamePassword(credentialsId: 'dockerhub-pat-rw', passwordVariable: 'PASS', usernameVariable: 'USER')]) {
        echo "[buildAndPushOCIImage]: Building image"
        sh('${CONTAINER_RUNTIME} build -t ${OCI_REG_ADDR}/${USER}/${IMAGE_NAME} .')

        echo "[buildAndPushOCIImage]: logging in to ${env.OCI_REG_ADDR}"
        sh('${CONTAINER_RUNTIME} login $OCI_REG_ADDR -u ${USER} -p ${PASS}')

        echo "[buildAndPushOCIImage]: pushing image "
        sh('${CONTAINER_RUNTIME} push ${OCI_REG_ADDR}/${USER}/${IMAGE_NAME}')
    }
}


def createContainerFile(jarFile){
    echo "[createContainerFile]: Creating Containerfile"
    sh("""
cat <<EOF > Containerfile
FROM ${env.BASE_IMAGE}
WORKDIR /app
COPY target/${jarFile} .
CMD ["-jar", "${jarFile}"]
    """)
}

def iacDeploy(){
    echo "[createContainerFile]: Creating Infrastructure"
    withCredentials([usernamePassword(credentialsId: 'aws_iam_user_access_key', passwordVariable: 'AWS_SECRET_ACCESS_KEY', usernameVariable: 'AWS_ACCESS_KEY_ID')]) {
        dir("extras/01_IaC_Automate_EC2"){
            sh("""
                terraform init \
                  -backend-config="bucket=${env.S3_BACKEND_BUCKET}" \
                  -backend-config="key=${env.PROJECT_NAME}/${env.S3_BACKEND_BUCKET}" \
                  -backend-config="region=${env.REGION}"

                terraform validate
                
                terraform apply -auto-approve \
                    -var="project_name=${env.PROJECT_NAME}" \
                    -var="region=${env.REGION}" \
                    -var="keypair_name=${env.EC2_KEY_PAIR_NAME}" \
                    -var="instance_type=${env.INSTANCE_TYPE}"
            """)
            env.EC2_SERVER_IP = sh(script:"terraform output -raw server_addr", returnStdout: true).trim()
        }
    }
}

def deployApplication() {
    echo '[deployApplication]: SERVER ADDRESS TO SSH: ${EC2_SERVER_IP}'

    echo '[deployApplication]: 90 sec sleep before asking podman to do something'
    sleep(time: 90, unit: 'SECONDS')
    
    sshagent(credentials: ['ec2_pem_for_ubuntu']) {
        withCredentials([usernamePassword(credentialsId: 'dockerhub-pat-rw', passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) { 
            
            echo '[deployApplication]: Checking podman whether it answers'
            sh "ssh -o StrictHostKeyChecking=no ubuntu@${EC2_SERVER_IP} 'podman image ls' " 

            echo '[deployApplication]: Trying to login docker.io'
            sh 'ssh -o StrictHostKeyChecking=no ubuntu@${EC2_SERVER_IP} "podman login ${OCI_REG_ADDR} -u $DOCKER_USER -p $DOCKER_PW" '

            echo '[deployApplication]: Pulling new image to host'
            sh """ ssh -o StrictHostKeyChecking=no ubuntu@${EC2_SERVER_IP} "podman pull ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}" """

            echo '[deployApplication]: Checking podman whether it answers'
            sh """
                ssh -o StrictHostKeyChecking=no ubuntu@${EC2_SERVER_IP} 'podman rm -f ${env.PROJECT_NAME} || true'
                ssh -o StrictHostKeyChecking=no ubuntu@${EC2_SERVER_IP} 'podman run -d -p 8080:8080 --name ${env.PROJECT_NAME} ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}' 
            """
        }
    }
}

return this

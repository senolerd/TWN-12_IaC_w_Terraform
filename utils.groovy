def buildMvn() {
    echo '[buildMvn]: Building'
    sh "mvn clean package" 
}

def buildAndPushOCIImage(){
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
                    -var="instance_type=${env.INSTANCE_TYPE}"
            """)
            env.EC2_SERVER_IP = sh(script:"terraform output -raw server_addr", returnStdout: true).trim()
        }
    }
}

def deployApplication() {
    echo '[deployApplication]: SERVER ADDRESS TO SSH: ${EC2_SERVER_IP}'
    // confirms that the network is up, sshd is running, and key are accepted before your script moves on
    sh """
        until ssh -o BatchMode=yes -o ConnectTimeout=2 -o StrictHostKeyChecking=accept-new "$EC2_SERVER_IP" "exit" 2>/dev/null; do
            echo "Waiting for SSH on $EC2_SERVER_IP..."
            sleep 2
        done 
    """

    // echo '[deployApplication]: 90 sec sleep before asking ${CTR_ENG} to do something'
    // sleep(time: 90, unit: 'SECONDS')
    
    sshagent(credentials: [ EC2_PRIVATE_KEY_ID ]) {
        withCredentials([usernamePassword(credentialsId: OCI_REG_CRED_ID , passwordVariable: 'DOCKER_PW', usernameVariable: 'DOCKER_USER')]) { 
            
            echo '[deployApplication]: Trying to login docker.io'
            sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} login ${OCI_REG_ADDR} -u $DOCKER_USER -p $DOCKER_PW '

            echo '[deployApplication]: Pulling new image to host'
            sh 'ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} pull ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}'

            echo '[deployApplication]: Checking ${CTR_ENG} whether is there running app, if so delete first, then run new version'
            sh '''
                ssh ubuntu@${EC2_SERVER_IP} "
                    ${CTR_ENG} rm -f ${PROJECT_NAME} > /dev/null &2>1 && 
                    while (( `$CTR_ENG ps -q --filter name=$PROJECT_NAME | wc -l` > 0 )); do sleep 1; done &&
                    ${CTR_ENG} run -d -p 8080:8080 --name ${PROJECT_NAME} ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}
                "
            '''
        }
    }
}

return this

            // sh '''
            //     ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} rm -f ${PROJECT_NAME} > /dev/null &2>1     
            //     ssh ubuntu@${EC2_SERVER_IP} while (( `$CTR_ENG ps -q --filter name=$PROJECT_NAME | wc -l` > 0 )) ;do sleep 1;done
            //     ssh ubuntu@${EC2_SERVER_IP} ${CTR_ENG} run -d -p 8080:8080 --name ${PROJECT_NAME} ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}
            // '''

            // sh '''
            //     ssh ubuntu@${EC2_SERVER_IP} "
            //         ${CTR_ENG} rm -f ${PROJECT_NAME} > /dev/null &2>1 && 
            //         while (( `$CTR_ENG ps -q --filter name=$PROJECT_NAME | wc -l` > 0 )); do sleep 1; done &&
            //         ${CTR_ENG} run -d -p 8080:8080 --name ${PROJECT_NAME} ${OCI_REG_ADDR}/${DOCKER_USER}/${IMAGE_NAME}
            //     "
            // '''
            
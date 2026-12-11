def utils

pipeline {
    agent any
    tools {
        maven 'Maven'
    }
    environment{
        PROJECT_NAME = "java-maven-app"
        // Container Settings
        CONTAINER_RUNTIME = "podman"
        BASE_IMAGE = "cgr.dev/chainguard/jre:latest"
        OCI_REG_ADDR = "docker.io"
        DOCKER_CRED_ID= "dockerhub-pat-rw" // Jenkins "Username/Password" kind of credential' id

        // AWS
        INSTANCE_TYPE = "t3.micro"
        AWS_CRED_ID = "aws_iam_user_access_key"
        REGION = "us-east-1"
        EC2_KEY_PAIR_NAME = "devops-key" // AWS side 
        PEM_CRED_ID = "ec2_pem_for_ubuntu" // "SSH Username with private key" kind of cred at Jenkins side

        // Terraform state S3 backend
        S3_BACKEND_BUCKET = "terraform-states-916371b2c66c" // Bucket should be created before pipeline run
        S3_BACKEND_KEY = "01/terraform.tfstate"
    }
    stages {
        stage("init") {
            steps {
                script {
                    utils = load "utils.groovy"
                    env.APP_VERSION = sh(script:"mvn help:evaluate -Dexpression=project.version -q -DforceStdout", returnStdout: true).trim()
                    env.IMAGE_NAME = "${env.PROJECT_NAME}:${env.APP_VERSION}-${env.GIT_COMMIT.take(7)}-b${env.BUILD_ID}"

                }
            }
        }          

        stage("Java Maven code build") {
            steps {
                script {
                    utils.buildMvn()
                }
            }
        }

        stage("Container Image Build") {
            steps {
                script {
                    utils.buildContainerImage()
                }
            }
        }

        stage("AWS Infra Deploy w/ EC2") {
            steps{
                script {
                    utils.iacDeploy()
                }
            }
        }

        stage("Deploy App to EC2/Podman"){
            steps{
                script{
                    utils.deployApplication()
                }
            }
        }
    }
}

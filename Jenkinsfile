def utils

pipeline {
    agent any
    tools {
        maven 'Maven'
    }
    options {
        disableConcurrentBuilds()
    }
    environment{
        PROJECT_NAME = 'java-maven-app'
        
        // Git settings
        GIT_SSH_PRIV_KEY_ID = 'devops-key-private' // for SSH connection
        GIT_COMMITTER_USER = 'Jenkins Automation'
        GIT_COMMITTER_EMAIL = 'jenkins@example.com'
        GIT_SKIP_SIGN = '[skip ci]'

        // Container Settings
        BASE_IMAGE = 'cgr.dev/chainguard/jre:latest'
        OCI_REG_ADDR = 'docker.io'
        OCI_REG_CRED_ID = 'docker-twn-12-pat-rw' // Jenkins 'Username/Password' kind of credential' id for Docker RW mode PAT

        // AWS
        INSTANCE_TYPE = 't3.micro'
        // AWS_AMI_TERM = 'ubuntu/images/hvm-ssd-gp3/ubuntu-resolute-26.04-amd64-server-*' // Ubuntu 26.04 LTS 64-bit(x86)
        AWS_AMI_TERM = 'ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*' // Ubuntu 24.04 LTS 64-bit(x86)
        
        AWS_CRED_ID = 'aws-jenkins-access-key'
        REGION = 'us-east-1'
        EC2_KEY_PAIR_NAME = 'devops-key' // AWS key pair name on the REGION above 
        EC2_PRIVATE_KEY_ID = 'ubuntu-devops-priv-twn12' // 'SSH Username with private key' kind of cred at Jenkins side

        // Terraform state S3 backend
        S3_BACKEND_BUCKET = "terraform-states-${REGION}-916371b2c66c" // Will be taken care of by pipeline
        S3_BACKEND_KEY = "${PROJECT_NAME}.tfstate"
    }
    stages {
        stage('init') {
            steps {
                script {
                    utils = load 'utils.groovy'
                    env.APP_VERSION = utils.getCurrentVersion()
                    utils.__init__()
                }
            }
        }          

        stage('Java Maven code build') {
            steps {
                script {
                    utils.buildMvn()
                }
            }
        }

        stage('OCI Image Build and Push') {
            steps {
                script {
                    utils.buildAndPushOCIImage()
                }
            }
        }

        stage('AWS Deploy VPC Infra and EC2 Instance') {
            steps{
                script {
                    utils.iacDeploy()
                }
            }
        }

        stage('Deploying Application') {
            steps{
                script {
                    utils.testApplication()
                    utils.deployApplication()
                }
            }
        }

        stage('Version Bump') {
            steps{
                script {
                    utils.versionBump()
                }
            }
        }

    }

    post{ 
        always{
            script {
                utils = load 'utils.groovy'
                utils.__init__()
                utils.cleanUpJenkins()
            } 
        }
    }
}

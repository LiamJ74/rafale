#!/bin/bash
# Lance des serveurs de stockage locaux (sur le Mac, joignables depuis la VM Parallels en 10.211.55.2) pour tester Rafale.
# Usage : tests/serveurs-de-test.sh start|stop   — mot de passe commun affiché au démarrage (utilisateur « rafale », MinIO « rafaletest »).
set -e
IP=10.211.55.2; D=${TMPDIR:-/tmp}/rafale-serveurs; NAMES="rafale-test-dav rafale-test-ftp2 rafale-test-ftps rafale-test-ssh"
if [ "$1" = stop ]; then docker stop $NAMES >/dev/null 2>&1 || true; pkill -f "minio server $D/minio" || true; exit 0; fi
mkdir -p $D/minio $D/dav $D/ftp2; P=${RAFALE_SECRET:-$(openssl rand -hex 12)}
[ -f $D/cert.pem ] || openssl req -x509 -newkey rsa:2048 -nodes -keyout $D/key.pem -out $D/cert.pem -days 30 -subj "/CN=rafale-test" 2>/dev/null
(MINIO_ROOT_USER=rafaletest MINIO_ROOT_PASSWORD=$P nohup minio server $D/minio --address $IP:9100 --console-address $IP:9101 >$D/minio.log 2>&1 &)
docker run -d --rm --name rafale-test-dav -p $IP:8091:8080 -v $D/dav:/data rclone/rclone:1.68.2 serve webdav /data --addr :8080 --user rafale --pass "$P" >/dev/null
docker run -d --rm --name rafale-test-ftp2 -p $IP:2120:2120 -p $IP:30010-30019:30010-30019 -v $D/ftp2:/data rclone/rclone:1.68.2 serve ftp /data --addr :2120 --user rafale --pass "$P" --passive-port 30010-30019 --public-ip $IP >/dev/null
docker run -d --rm --name rafale-test-ftps -p $IP:2121:21 -p $IP:21000-21010:21000-21010 -v $D:/certs:ro -e USERS="rafale|$P|/home/rafale" -e ADDRESS=$IP -e MIN_PORT=21000 -e MAX_PORT=21010 -e TLS_CERT=/certs/cert.pem -e TLS_KEY=/certs/key.pem delfer/alpine-ftp-server:latest >/dev/null
docker run -d --rm --name rafale-test-ssh -p $IP:2222:2222 -e PUID=1000 -e PGID=1000 -e USER_NAME=rafale -e USER_PASSWORD="$P" -e PASSWORD_ACCESS=true lscr.io/linuxserver/openssh-server:latest >/dev/null
sleep 4; curl -s -o /dev/null --aws-sigv4 "aws:amz:us-east-1:s3" --user "rafaletest:$P" -X PUT http://$IP:9100/rafale || true
echo "mot de passe : $P   (S3 http://$IP:9100 bucket rafale · WebDAV http://$IP:8091 · FTP $IP:2120 · FTPS explicite $IP:2121 · SFTP/SCP $IP:2222)"

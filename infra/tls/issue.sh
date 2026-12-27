#!/bin/sh
# =============================================================================
# Our own certificate authority, for the network inside: every service gets a
# certificate with its name, signed by us, and trusts nobody else. So a service
# can prove who it is (mTLS), and nobody in the network can listen or stand in
# for the database.
#
# Runs on every start (compose service "certs"). Each service has a volume of its
# own, with its own key and the public certificate of the authority. The key of the
# authority stays in a volume that no other container gets.
#
# A certificate is valid for 90 days and replaced in its last 30. Postgres, Envoy
# and both services notice a new file by themselves or at their next start; an
# alert (CertificateExpiresSoon) says when that did not happen.
#
# In Kubernetes cert-manager does this job.
# =============================================================================
set -eu
umask 077

CA=${AUTHORITY_DIR:-/authority}
CERTS=${CERTS_DIR:-/certs}
DAYS=${CERT_DAYS:-90}   # (CERT_EXTRA_NAME is for tests: what their machine is called from inside a container)
RENEW_BEFORE=$((${CERT_RENEW_DAYS:-30} * 86400))

if ! openssl x509 -in $CA/ca.crt -noout -checkend $((365 * 86400)) >/dev/null 2>&1; then
  openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out $CA/ca.key.new
  openssl req -x509 -new -key $CA/ca.key.new -sha256 -days 3650 -subj "/O=uber-platform/CN=uber-platform internal CA" \
    -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" -out $CA/ca.crt.new
  mv $CA/ca.key.new $CA/ca.key
  mv $CA/ca.crt.new $CA/ca.crt
  echo "authority: new"
fi

# issue NAME OWNER: NAME is the host name the others call it by, and its folder.
issue() {
  name=$1 owner=$2 dir=$CERTS/$1
  mkdir -p $dir
  if openssl verify -CAfile $CA/ca.crt $dir/tls.crt >/dev/null 2>&1 \
      && openssl x509 -in $dir/tls.crt -noout -checkend $RENEW_BEFORE >/dev/null 2>&1 \
      && [ -s $dir/tls.key ] && [ -s $dir/tls.pem ] && cmp -s $CA/ca.crt $dir/ca.crt; then
    echo "$name: still good"
    return
  fi
  work=$(mktemp -d $dir/.new.XXXXXX)                # in the same volume, or the mv below would be a copy
  openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out $work/tls.key
  cat > $work/ext <<EOF
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth,clientAuth
subjectAltName=DNS:$name,DNS:localhost,IP:127.0.0.1${CERT_EXTRA_NAME:+,DNS:$CERT_EXTRA_NAME}
EOF
  openssl req -new -key $work/tls.key -subj "/O=uber-platform/CN=$name" -out $work/csr
  openssl x509 -req -in $work/csr -CA $CA/ca.crt -CAkey $CA/ca.key -set_serial "0x$(openssl rand -hex 16)" -sha256 \
    -days "$DAYS" -extfile $work/ext -out $work/tls.crt 2>/dev/null
  cat $work/tls.key $work/tls.crt > $work/tls.pem   # both in one file, as Kafka wants it
  cp $CA/ca.crt $work/ca.crt
  rm $work/csr $work/ext
  chmod 400 $work/tls.key $work/tls.pem
  chmod 444 $work/tls.crt $work/ca.crt
  chown "$owner" $work/*
  chmod 555 $dir
  mv -f $work/* $dir/                               # a reader sees the old file or the new one, never half of one
  rmdir $work
  echo "$name: new, for $DAYS days"
}

for service in $SERVICES; do
  issue "${service%%=*}" "${service#*=}"
done

# For those that only have to recognise the others (the exporters).
if [ -d $CERTS/public ]; then
  cp $CA/ca.crt $CERTS/public/ca.crt.new
  chmod 444 $CERTS/public/ca.crt.new
  mv $CERTS/public/ca.crt.new $CERTS/public/ca.crt
fi

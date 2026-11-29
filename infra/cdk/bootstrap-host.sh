# Included in Amazon Linux 2023 EC2 user data after the creation-signal trap.
dnf install -y aws-cfn-bootstrap docker jq java-17-amazon-corretto-headless openssl
systemctl enable --now docker amazon-ssm-agent
for tool in aws python3 bash jq curl flock keytool; do command -v "$tool" >/dev/null; done

# Use only self-signed roots from the regional AWS RDS trust bundle.
work=$(mktemp -d)
cd "$work"
curl --fail --silent --show-error --retry 4 --proto '=https' \
  "https://truststore.pki.rds.amazonaws.com/$AWS_REGION/$AWS_REGION-bundle.pem" -o bundle.pem
awk '/^-----BEGIN CERTIFICATE-----/ {file=sprintf("ca-%02d.pem", ++n)} file {print > file}
     /^-----END CERTIFICATE-----/ {close(file); file=""}' bundle.pem
for cert in ca-*.pem; do
  subject=$(openssl x509 -in "$cert" -noout -subject -nameopt RFC2253)
  issuer=$(openssl x509 -in "$cert" -noout -issuer -nameopt RFC2253)
  [[ ${subject#subject=} == "${issuer#issuer=}" ]] || continue
  openssl verify -check_ss_sig -CAfile "$cert" "$cert"
  keytool -importcert -noprompt -file "$cert" -alias "${cert%.pem}" \
    -storetype PKCS12 -keystore rds-truststore.p12 -storepass changeit
done
keytool -list -storetype PKCS12 -keystore rds-truststore.p12 -storepass changeit >/dev/null
install -d -m 0755 /etc/algorhythm
install -m 0644 rds-truststore.p12 /etc/algorhythm/rds-truststore.p12
cd /
rm -rf -- "$work"

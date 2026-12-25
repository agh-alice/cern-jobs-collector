#!/usr/bin/env bash
# Puts a renewed Grid certificate, its key and its passphrase into the Secret, after looking whether they belong together. A
# wrong one shows only when the programs start again, and then nothing works.
#
#   NAMESPACE=... SECRET=... CERTIFICATE=usercert.pem KEY=userkey.pem PASSPHRASE_FILE=file CONFIRM=yes scripts/certificate-renew.sh
#
# Three files. No secret is printed or stands on a command line, and nor does the name in the certificate.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
days=${DAYS:-30}
for one in CERTIFICATE KEY PASSPHRASE_FILE; do # without saying what it is instead: it could be the passphrase itself
  [ -f "${!one-}" ] || die "$one= has to be a file"
done
[ -n "${SECRET-}" ] || die "SECRET= is not set: the Secret with the certificate. If another one fills it, that other one"

[ -s "$PASSPHRASE_FILE" ] && [ -n "$(tail -c 1 "$PASSPHRASE_FILE")" ] || die "$PASSPHRASE_FILE is empty or ends with a newline, which would belong to the passphrase: printf '%s' ... > file"
new=$(openssl x509 -in "$CERTIFICATE" -noout -pubkey 2>/dev/null) || die "$CERTIFICATE is no PEM certificate"
openssl x509 -in "$CERTIFICATE" -noout -checkend $((days * 86400)) >/dev/null || die "$CERTIFICATE ends within $days days: is it the old one?"
public=$(openssl pkey -in "$KEY" -passin "file:$PASSPHRASE_FILE" -pubout 2>/dev/null) || die "the passphrase does not open $KEY, or that is no PEM key"
[ "$new" = "$public" ] || die "$KEY is not the key of $CERTIFICATE"

cluster_was_given
which_cluster
# shellcheck disable=SC2016 # a template of kubectl's
about=$(kube get secret "$SECRET" --output='go-template={{range .metadata.ownerReferences}}{{.kind}}/{{.name}} {{end}}|{{range $key, $value := .data}}{{$key}} {{end}}') ||
  die "no Secret $SECRET here. Is this the right cluster?"
[ -z "${about%|*}" ] || die "$SECRET is filled by ${about%|*}: replace it where that takes it from, or it comes back"
[ "${about#*|}" = "pem-passphrase usercert.pem userkey.pem " ] || die "$SECRET has other keys than usercert.pem, userkey.pem and pem-passphrase: ${about#*|}"
subject() { openssl x509 -noout -subject -nameopt RFC2253; }
before=$(kube get secret "$SECRET" --output='jsonpath={.data.usercert\.pem}' | base64 --decode | subject) || die "there is no certificate in $SECRET now to compare with"
[ "$before" = "$(subject <"$CERTIFICATE")" ] || die "the new certificate is for another name than the one in $SECRET. CERN knows us by it. If that is meant, replace the Secret by hand"

end=$(openssl x509 -in "$CERTIFICATE" -noout -enddate)
echo "Puts the certificate that is valid until ${end#notAfter=}, its key and its passphrase into the Secret $SECRET. They belong"
echo "together, and the name in it is the same as now."
confirmed
kubectl create secret generic "$SECRET" --dry-run=client --output='jsonpath={"{\"data\":"}{.data}{"}"}' \
  --from-file=usercert.pem="$CERTIFICATE" --from-file=userkey.pem="$KEY" --from-file=pem-passphrase="$PASSPHRASE_FILE" |
  kube patch secret "$SECRET" --type=merge --patch-file=/dev/stdin
echo "Done. The pods get it within a minute or two, or later if another Secret is filled from this one. The programs read it only"
echo "when they start: make mlclient-restart, make fetcher-restart, and then make certificate."

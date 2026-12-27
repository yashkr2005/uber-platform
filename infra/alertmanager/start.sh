#!/bin/sh
# Decides where alerts go, then starts Alertmanager.
#
#   ALERT_MAIL_TO set    a real mailbox, through Brevo (free: 300 mails a day), encrypted
#   otherwise            Mailpit on this machine, as alertmanager.yml says
#
# In production (STAND_INS=no) the second one is refused: an alert that nobody reads is
# worse than none, because everybody believes that all is well.
set -eu
umask 077
config=/tmp/alertmanager.yml
if [ -n "${ALERT_MAIL_TO:-}" ]; then
  if [ -z "${BREVO_SMTP_LOGIN:-}" ] || [ -z "${BREVO_SMTP_KEY:-}" ] || [ -z "${MAIL_FROM:-}" ]; then
    echo "ALERT_MAIL_TO needs BREVO_SMTP_LOGIN, BREVO_SMTP_KEY and MAIL_FROM too (infra/.env.example)" >&2
    exit 1
  fi
  case "$ALERT_MAIL_TO$BREVO_SMTP_LOGIN$MAIL_FROM" in *[\'\|\\]*) echo "A mail setting has a character that cannot be right" >&2; exit 1;; esac
  printf %s "$BREVO_SMTP_KEY" > /tmp/smtp-key        # not in the config, which Alertmanager shows on its page
  sed -e "s|^  smtp_smarthost:.*|  smtp_smarthost: smtp-relay.brevo.com:587\n  smtp_auth_username: '$BREVO_SMTP_LOGIN'\n  smtp_auth_password_file: /tmp/smtp-key|" \
      -e "s|^  smtp_from:.*|  smtp_from: '$MAIL_FROM'|" -e "s|^  smtp_require_tls:.*|  smtp_require_tls: true|" \
      -e "s|^\( *- to:\).*|\1 '$ALERT_MAIL_TO'|" /etc/alertmanager/alertmanager.yml > $config
elif [ "${STAND_INS:-yes}" != yes ]; then
  echo "Nobody would hear about an alert: set ALERT_MAIL_TO in infra/.env, or start with STAND_INS=yes" >&2
  exit 1
else
  cp /etc/alertmanager/alertmanager.yml $config
fi
unset BREVO_SMTP_KEY
exec /bin/alertmanager "$@"

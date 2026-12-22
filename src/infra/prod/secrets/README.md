# secrets/ — host-side secret files (never committed)

This folder is bind-mounted into containers by `docker-compose.prod.yml`. Its contents are copied to
the VM and placed by hand (or by the deploy workflow's secret handling, T123); they are never in git.
The root `.gitignore` ignores everything here except this README.

## fcm-service-account.json

Firebase Admin SDK service-account credentials for `notification-service` (push notifications).
It is only read by the `full` compose profile.

- Create it in the Firebase console (Project settings > Service accounts > Generate new private
  key) and save it on the host as `src/infra/prod/secrets/fcm-service-account.json`.
- It is mounted read-only at the path given by `FCM_CREDENTIALS_JSON` (default
  `/run/secrets/fcm-service-account.json`).
- Do NOT copy the dev dummy file from `src/infra/secrets/`: that one is a syntactically valid fake
  and would make push notifications fail silently in production.
- If the file is missing when the `full` profile starts, Docker creates an empty DIRECTORY with that
  name on the host and notification-service then fails to read its credentials. Place the file
  before starting the profile, and delete the stray directory if it was created.
- Keep it out of backups and chat logs; rotate the key in the Firebase console if it ever leaks.

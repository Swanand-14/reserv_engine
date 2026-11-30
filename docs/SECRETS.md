# Secrets and configuration

No secret may be committed. The app reads all of them from environment variables.

| Variable | Required | Purpose |
|---|---|---|
| `JWT_SECRET` | yes (no default; startup fails without it) | HMAC key that signs login JWTs. At least 32 bytes. |
| `DATABASE_USERNAME` | no (default `root`) | MySQL user. |
| `DATABASE_PASSWORD` | yes outside docker-compose dev | MySQL password. |
| `MYSQL_ROOT_PASSWORD` | yes for `docker compose` | Root password for the dev MySQL container (read from `.env`). |

Razorpay variables are added in Phase 1.

## Rotating the JWT secret (do this now)

The previous `jwt.secret` and the `root/root` database credentials were committed
to a **public** repository. Treat both as compromised, even for dev: anyone can
mint a valid token for any user id and role (including `PLATFORM_ADMIN`) with the
old secret. Rotating is required; deleting the line from the file is not enough,
because the value stays in git history.

1. Generate a new secret: `openssl rand -base64 48`
2. Set it as `JWT_SECRET` in every environment that ran the old value
   (local shell/IDE, any EC2 or other deployment).
3. Restart the app. Every existing session is invalidated; users log in again.
   (Tokens live 60 minutes anyway.)
4. Never reuse the old value anywhere. A git-history rewrite is optional once
   the secret is rotated, since the old value no longer grants anything.
5. For any deployed database that used `root/root`, change that password and
   stop exposing port 3306 publicly.

Future rotations follow the same steps. There is no dual-key grace period, so
rotation logs everyone out.

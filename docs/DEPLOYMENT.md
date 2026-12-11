# Deployment

The stack is `compose.prod.yaml`. It is a different file from `compose.yaml`, which is
for development and must not be deployed — it defaults the Spring profile back to `dev`
(booting on the published development JWT key, crypto master key and admin password),
hardcodes the database password, and publishes Postgres and Redis on every interface.

```bash
EMS_IMAGE=aouaq/emsbackend:1.0.1 \
  docker compose -f compose.prod.yaml --env-file .env.production up -d
```

`--env-file` is not optional. Compose reads two different things from two different
places: `${...}` in the compose file is substituted from the shell or `--env-file`,
while the `env_file:` entry inside the service is what reaches the container. Both need
`.env.production`.

`EMS_IMAGE` has no default, so every deployment names its version. `latest` makes "roll
back to what was working" a question nobody can answer.

## The trap that cost the first deployment a day

**`docker restart` does not reload `.env`.** Editing the environment file and restarting
gives you a container still running the old values — which is how a valid 32-byte
`APP_CRYPTO_MASTER_KEY` on disk sat beside an invalid one inside the container, and the
backend restart-looped against an error that correctly described a key the file no longer
contained.

Recreate instead:

```bash
docker compose -f compose.prod.yaml --env-file .env.production up -d --force-recreate app
```

To see what a running container actually has, ask the container, not the file:

```bash
docker compose -f compose.prod.yaml exec app printenv | grep APP_
```

## Ubuntu, AppArmor and Postgres

On Ubuntu hosts, AppArmor denies a signal `gosu` sends during first-run initialisation.
The entrypoint hangs, the database is never created, and the container sits "running but
unhealthy" over an empty volume — with nothing useful in its own logs. The giveaway is in
the kernel log:

```bash
sudo dmesg | grep -i apparmor | tail
```

`compose.prod.yaml` already carries `security_opt: ['apparmor:unconfined']` on the
postgres service, which exempts that one container rather than weakening the host policy.
Nothing further to do; this note is so the next person recognises the symptom.

## What the application checks for you at startup

Both already exist — a failure here is the application telling you something true:

- `CryptoService` rejects a blank `APP_CRYPTO_MASTER_KEY` outside `dev`, one that is not
  valid base64, and one that does not decode to exactly 32 bytes.
- `SecurityStartupValidator` refuses to start if `APP_JWT_SECRET`,
  `APP_CRYPTO_MASTER_KEY` or `APP_ADMIN_PASSWORD` is still a published development value.

**Never "fix" a crypto-key error by generating a new key.** Emoncms access keys in the
database are encrypted under the old one; a new key starts cleanly and then returns null
for every stored key. Recover the original.

## Health

```
/actuator/health            aggregate
/actuator/health/readiness  serving traffic
/actuator/health/liveness   process is alive
```

Readiness is what the image's `HEALTHCHECK` and the compose healthcheck use. The
aggregate folds in the SMTP probe, so where mail is blocked it reports the whole service
down after a 20-second timeout — a mail outage read as a dead instance is how a restart
loop begins. `APP_MAIL_HEALTH_ENABLED=true` restores that probe where the relay is
reachable.

## Reverse proxy

The app publishes to `127.0.0.1:8082` only. Terminate TLS in front of it and proxy to
that address. The proxy must set `X-Forwarded-For`, and `APP_TRUSTED_PROXIES` must name
it — otherwise every request appears to come from the proxy and the rate limiter buckets
the entire internet together. Behind a Docker-published port the proxy arrives from the
Docker network's gateway (e.g. `172.18.0.1`), so trust the bridge range, not one address:
`APP_TRUSTED_PROXIES=127.0.0.1,172.16.0.0/12`. Entries are IPv4 or IPv6 addresses or CIDR
ranges; a hostname is refused at startup.

## Sessions

A signed-in session ends at logout, a password reset, an account change, or after
`APP_JWT_REFRESH_EXPIRATION` (default `3650d`) without any refresh. Every refresh restarts
that clock, so the app and its background alarm watch keep a session alive. A rotated
token stays retryable for `APP_JWT_REFRESH_REPLAY_WINDOW` (default `30d`) so a lost reply
does not sign anyone out.

A committed nginx config lives at `deploy/nginx/dev.aouaq.site.conf`. Copy it to
`/etc/nginx/sites-available/`, symlink to `sites-enabled/`, then reload nginx.

### SSE alarm stream requires buffering disabled

nginx buffers proxied responses by default (`proxy_buffering on`). For normal endpoints
that is harmless; for the SSE stream at `/api/me/alarms/stream` and
`/api/admin/alarms/stream` it means heartbeat bytes sit in the proxy buffer and never
reach the client. The client's read timeout fires, it disconnects, and the reconnect loop
starts hammering `/api/auth/refresh` into the rate limiter.

Two independent protections are already in place, so both would have to be removed for
this to regress:

1. **Response header** — the backend sets `X-Accel-Buffering: no` on every stream
   response. nginx honours this header to disable buffering for that one response.
2. **Location block** — `deploy/nginx/dev.aouaq.site.conf` has a dedicated
   `location ~ ^/api/(me|admin)/alarms/stream$` block with `proxy_buffering off` and
   `proxy_read_timeout 1h` (the emitter lifetime is 30 min; nginx's default 60 s is
   shorter than the rollover interval).

If the stream ever stops working again, check these two things first.

## Rolling back

Images are versioned, so a rollback is the previous tag:

```bash
EMS_IMAGE=aouaq/emsbackend:1.0.0 \
  docker compose -f compose.prod.yaml --env-file .env.production up -d app
docker compose -f compose.prod.yaml ps          # wait for (healthy)
```

Flyway migrations are forward-only. Rolling the image back does **not** roll the schema
back, so a release containing a destructive migration is not safely reversible this way —
check `src/main/resources/db/migration` before relying on it.

## Backups

Both volumes matter, for different reasons.

`ems-postgres-data` is the system of record:

```bash
docker compose -f compose.prod.yaml exec -T postgres \
  pg_dump -U "$DB_USER" "$DB_NAME" | gzip > "ems-$(date +%F).sql.gz"
```

Restoring is only half the job — the dump's encrypted Emoncms keys are readable only with
the `APP_CRYPTO_MASTER_KEY` that was current when they were written. Back up that key
with the dump, somewhere else.

`ems-redis-data` holds refresh tokens. It does not need backing up — losing it signs
everyone out, which is recoverable — but it does need to **persist across restarts**, which
is why the service runs with `--appendonly yes` over a named volume. Without both, every
restart ends every session on the fleet.

## Memory

Roughly 1.3 GB of a 2 GB box: 768m app, 384m postgres, 128m redis. The JVM sizes its heap
from the container limit (`-XX:MaxRAMPercentage=65` in the image), so `mem_limit` on the
app service is the one number that governs it. Watch with:

```bash
docker stats --no-stream
```

If the app is killed with exit code 137 it hit the limit; raise `mem_limit` rather than
the percentage, so the JVM and the cgroup keep agreeing.

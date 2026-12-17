# Velocorner deployment guide

## Production release

CircleCI uses a dynamic configuration: [`.circleci/config.yml`](.circleci/config.yml)
runs the `path-filtering` orb, compares the push against the previous commit on
the same branch, and only runs workflows for the changed components:

- `^backend/` → `backend` workflow (`build-backend`, then `restart-stack` on `master`)
- `^frontend/` → `frontend` workflow (`build-frontend`, then `restart-stack` on `master`)
- `^\.circleci/` → both workflows

The workflows live in [`.circleci/continue_config.yml`](.circleci/continue_config.yml).
Pushes to any other branch only compile/test the changed component. On `master`:

1. `build-backend` runs `sbt Compile/compile` and `sbt Test/test` with PostgreSQL
   16, then generates Swagger with `sbt "web-app/swagger"`, builds the Play fat
   JAR with `sbt "web-app/assembly"`, and publishes `peregin/velocorner.com:latest`
   for `linux/arm64`.
2. `build-frontend` runs the Vitest suite and the Vite build with Node 24, then
   builds the production image in Docker and publishes
   `peregin/velocorner.frontend:latest` for `linux/arm64`.
3. `restart-stack` SSHes into `velocorner.com` as `DEPLOYER_USER` and invokes
   `/opt/velocorner/deploy.sh`. The production host owns that script, the service
   definitions, and the TLS proxy configuration. The CircleCI `peregin` context
   supplies deployment settings including `DOCKERHUB_PASSWORD` and `DEPLOYER_USER`.

If a release touches both components, both workflows deploy and each restarts the
stack; the second restart picks up both new images.

The crawler is published separately with `backend/crawler-service/deploy.sh`. That
script assembles the crawler and pushes `peregin/velocorner.crawler:latest` for
ARM64. Each repository `deploy.sh` pushes to Docker Hub. Use a local Docker build
to inspect an image without publishing it.

[CircleCI workflow](.circleci/continue_config.yml) · [Backend image](backend/web-app/Dockerfile) ·
[Frontend image](frontend/Dockerfile) · [Crawler publish script](backend/crawler-service/deploy.sh)

## Runtime configuration

- **Ingress.** Serve the public origin over HTTPS. Route `/api/*`, `/docs`,
  `/swagger.json`, `/assets/swagger.json`, and `/assets/swagger-ui/*` to Play
  on port 9000. Send the React routes and frontend assets to Caddy on port 3000.
  Caddy serves the Vite bundle and falls back to `index.html` for client-side
  routes. Keep the Swagger paths specific because both services use `/assets/`.
  [Play routes](backend/web-app/conf/routes) · [Caddy configuration](frontend/Caddyfile.live)
- **Backend.** Supply `DB_URL` (a PostgreSQL JDBC URL), `DB_USER`, and
  `DB_PASSWORD` through the runtime environment or private application config.
  Provide `JWT_SECRET`, `STRAVA_API_ID`, and `STRAVA_API_SECRET` for
  authentication. The legacy Play login also uses `STRAVA_API_CALLBACK`. Set
  `play.http.secret.key` in private configuration. Use `CRAWLER_URL`,
  `RATES_URL`, and `WEATHER_URL` for the corresponding integrations. The
  backend runs Flyway migrations when it
  initializes storage. Provision the database first and give the configured
  user the permissions required by the migrations.
  [Configuration keys](backend/data-provider/src/main/scala/velocorner/SecretConfig.scala) ·
  [Storage initialization](backend/web-app/app/controllers/ConnectivitySettings.scala)
- **Frontend.** `VITE_API_HOST` controls API requests and `VITE_WEB_HOST`
  controls the browser origin used for the OAuth callback at `/oauth/strava`.
  Both default to `https://velocorner.com`. Set them before building for a
  different origin. The checked-in Dockerfile uses the defaults. For a custom
  Docker build, pass the values to the Vite build stage. Container runtime
  environment variables cannot change the already-built bundle. If the API
  and frontend have separate origins, use the frontend origin in Play's CORS
  configuration and register the matching OAuth callback.
  [API client](frontend/src/service/ApiClient.js) · [OAuth flow](frontend/src/service/auth.ts)

## Build locally without publishing

From the repository root, use the project's sbt launcher in `backend/` with JDK
25, Node 24 for a local frontend build in `frontend/`, and Docker for container
builds.

```sh
cd backend && sbt "web-app/swagger" "web-app/assembly" && cd ..
docker build -t velocorner-backend:local backend/web-app
docker build -t velocorner-frontend:local frontend
```

To build just the frontend bundle, run `npm ci` and `npm run build` from
`frontend/`. Vite writes the bundle to `frontend/dist/`.

## Verify a release

Check that the changed component's workflow and its `restart-stack` job
succeeded. Then run the public smoke checks.

```sh
curl -fsS https://velocorner.com/ -o /dev/null
curl -fsS https://velocorner.com/api/ping
curl -fsS https://velocorner.com/docs -o /dev/null
curl -fsSL https://velocorner.com/swagger.json -o /dev/null
```

Expect the ping JSON to contain `"status":"ok"`. In a browser, confirm the
homepage loads its assets, open a client-side route directly, and check that
Swagger loads its API definition. For releases that touch login or product
search, exercise the affected flow too.

For a failed release, check the corresponding CircleCI job first. If all images
published, check the production host's container health and logs for Play,
Caddy, and any affected dependency. The backend container probes `/api/ping`.
The frontend container probes `/health`, which currently uses Caddy's SPA
fallback. A healthy frontend container alone doesn't verify API routing.

Both publish jobs write mutable `latest` tags. If a publish job fails, confirm
both tags come from the same release before restarting. If a newer publish
has changed either tag, use a fresh release workflow to publish both images.
To roll back a bad release, publish a revert through the normal workflow
after checking that the earlier application code can use the current database
schema. If a migration is incompatible, coordinate database recovery before
restarting with the older code.

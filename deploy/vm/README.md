# Deploying VeloCache on one VM (E3)

Everything runs in Docker Compose on a single Linux VM: the proxy, one Redis per arm (LRU,
LFU, frequency rule, learned model), the synthetic origin, and optionally a steady load so
the public dashboard shows the arms diverging. Only the proxy's port is published.

## What you need

- A Linux VM with **at least 2 GB of memory**, Ubuntu 22.04 or 24.04, x86-64 or Arm. The
  container limits add up to about 1.7 GB: proxy 768 MB, origin 320 MB, four Redis at
  96 MB, demo 256 MB (measured use under the demo load: about 1.2 GB).
  A 1 GB free-tier instance is too small. Oracle Cloud's Always Free Arm instances are large
  enough when capacity is available; any 2 GB VM from another provider also works.
- Port 8080/tcp (or your `PUBLIC_PORT`) open in the provider's firewall.
- A trained model directory, which is not in git (`ml/models/` is ignored). Copy for
  example `ml/models/upload-scaled-hits/` to `deploy/vm/models/upload-scaled-hits/` on the VM.

## Steps

```bash
git clone <your fork of this repository> velocache && cd velocache
mkdir -p deploy/vm/models
# from your laptop: scp -r ml/models/upload-scaled-hits <vm>:velocache/deploy/vm/models/
bash deploy/vm/setup.sh          # first run installs Docker; log out, log in, run again
DEMO=1 bash deploy/vm/setup.sh   # with the steady demo load
```

`setup.sh` writes `deploy/vm/.env` on its first run (port, cache size, model version, admin
token). Edit it and run `setup.sh` again to change any of them.

Then open `http://<vm address>:8080/admin/dashboard`.

## What is exposed

| Path | Access |
|---|---|
| `/obj/...` through the proxy | public: it is the cache being demonstrated |
| `/admin/dashboard`, `/admin/stats` | public, read-only |
| `/admin/purge`, `/admin/models/reload` | disabled unless `VELOCACHE_ADMIN_TOKEN` is set in `.env`; then need it in `X-Admin-Token` |
| `/actuator/health`, `/actuator/prometheus` | public; remove `prometheus` from the exposure list if you don't want metrics visible |
| Redis, origin | not published; reachable only inside the compose network |

The proxy speaks plain HTTP. For HTTPS, put a reverse proxy with automatic certificates
(for example Caddy) in front of port 8080, or use the provider's load balancer.

## Settings in this deployment

The admission rules use the thresholds chosen on the validation window with Redis's
real memory cost charged (docs/results.md section 6): frequency rule α 1, threshold 1.5;
learned model α 0.75, threshold 1.5. The cache size per arm is 32 MB, the size the
benchmark used.

## Tested, and what is not

`DEMO=1 bash deploy/vm/setup.sh` was run end to end on the development laptop (Docker
Desktop 29.9, x86-64). The image builds (222 MB compressed; the first build takes about
6 minutes, most of it Gradle inside the build stage), the model loads and reproduces its
reference scores, all four arms serve the demo load with no origin errors, and
`/admin/purge` answers 403 without the token. Two fixes came out of it: the proxy now
waits for the origin's port before starting (it used to time out on the first thousand
requests), and its memory limit went from 640 MB to 768 MB (it reached 656 MB).

Not tested: a real cloud VM, an Arm machine, and running for days. Building the image
pulls the `eclipse-temurin:25` JDK and JRE images.

## Stop and remove

```bash
docker compose -f deploy/vm/compose.yml --profile demo down
```

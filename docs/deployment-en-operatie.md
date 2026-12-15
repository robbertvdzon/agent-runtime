# Deployment en operatie

## Omgevingen

| Omgeving | Providers | Worker-API | Namespace | Database | Route |
| --- | --- | --- | --- | --- | --- |
| Acceptatie | Alleen `MOCKED` | Uit | `agent-runtime-acceptance` | H2 in-memory | `agent-runtime-acceptance.vdzonsoftware.nl` |
| Productie | `CODEX`, `CLAUDE` | Aan | `agent-runtime` | PostgreSQL op 5 GiB PVC | `agent-runtime.vdzonsoftware.nl` |

Acceptatie weigert Codex en Claude, blokkeert `/v2/workers` en verliest H2-data bij een nieuwe pod.
De overlay zet alle consumerallowlists expliciet op `MOCKED`; de server weigert te starten als de
acceptatieconfiguratie die grens verruimt of de worker-API activeert. Productie weigert
mockuitvoering en bewaart data in PostgreSQL.

Cloudflare beëindigt publieke HTTPS en bereikt de OpenShift-route via HTTP. De routes gebruiken
`insecureEdgeTerminationPolicy: Allow` om een redirectlus achter de proxy te voorkomen. Beide
omgevingen gebruiken dezelfde serverartifact en hetzelfde `/v2`-contract.

## OpenShift-secrets

De lokale, gitignored bron is `secrets.env` met mode `0600`:

```bash
./deploy/initialize-secrets.sh
./deploy/seal-secrets.sh
```

`initialize-secrets.sh` neemt aanwezige Factory-servicetokens over zonder ze te tonen en genereert
ontbrekende waarden. `seal-secrets.sh` maakt afzonderlijke namespacegebonden Sealed Secrets voor
acceptatie en productie. De versleutelde manifests staan onder de deploymentoverlays in Git; het
bronbestand wordt nooit gecommit.

De serversecretset bevat databaseconfiguratie, zes bearercredentials, Google OAuth-client-ID,
beheerderallowlist en sessieondertekeningssecret. Productiestart faalt wanneer tokens leeg, te kort
of lokale standaardwaarden zijn, of wanneer Google-login niet volledig is geconfigureerd.

`AR_HKH_AUTOPILOT_TOKEN` en `AR_HKH_TOKEN` zijn zelfstandige consumentcredentials. De eerste mag
alleen `APPLICATION_WORK` met projectprefix `HKH_AUTOPILOT` aanvragen; de tweede alleen
`APPLICATION_WORK` met prefix `HKH`. Geen van beide heeft worker-, beheer- of repositoryrechten.
`deploy/configure-hkh-local-secret.sh` kan de tweede credential zonder weergave naar de genegeerde
`secrets.env` van een siblingcheckout `../hkh` overnemen en zet die file op mode `0600`.

PvdD gebruikt eveneens een zelfstandige consumentcredential en mag uitsluitend
`APPLICATION_WORK` met environmentprefix `PVDD` aanvragen. `AR_PVDD_TOKEN` is het productietoken;
`AR_PVDD_ACCEPTANCE_TOKEN` bestaat alleen in de lokale sealbron en wordt bij sealing als
`AR_PVDD_TOKEN` in namespace `agent-runtime-acceptance` geplaatst. Acceptance staat uitsluitend
de combinatie `mock`/`mock`/`MOCK` toe (de modelallowlist bevat daarnaast nog het vroegere
`mock-model`); productie
vereist expliciete echte providers en modellen.

## CI en releaseketen

`.github/workflows/verify.yml` draait voor pull requests en iedere push naar `main`:

- Flutter-tests en release-webbuild;
- Maven `verify`, inclusief server-, worker-, integratie- en Modulithtests;
- server-Dockerbuild;
- rendercontrole van acceptatie- en productie-Kustomize-overlays.

De verificatiejob publiceert de gecontroleerde serverimage. Na een groene `main`-verificatie
start `.github/workflows/images.yml` voor de onafhankelijke execution-image en releasepins:

```text
ghcr.io/robbertvdzon/agent-runtime-server:main
ghcr.io/robbertvdzon/agent-runtime-server:sha-<main-commit>
ghcr.io/robbertvdzon/agent-runtime-execution:main
ghcr.io/robbertvdzon/agent-runtime-execution:tree-<execution-images-tree-id>
```

De execution-image wordt per architectuur native gebouwd: `linux/arm64` voor Docker op Apple Silicon en
`linux/amd64` voor Intel-servers. De tussentags `tree-<id>-arm64` en `tree-<id>-amd64` worden tot één
manifest `tree-<id>` samengevoegd. De serverimage gebruikt `linux/amd64`.

Nadat de benodigde images beschikbaar zijn, past de workflow `deploy/base/kustomization.yaml` aan naar de
immutable servertag en pusht een `[skip ci]`-systeemcommit naar `main`. Daardoor ontstaat geen
nieuwe buildlus.

## Automatische uitrol

De Argo CD Applications `agent-runtime-acceptance` en `agent-runtime` volgen `main`. Zij hebben
automatische synchronisatie, prune en self-heal. De image-pincommit activeert de rollout naar beide
namespaces.

De uitrolstatus is zichtbaar met:

```bash
oc get applications.argoproj.io -n argocd \
  agent-runtime agent-runtime-acceptance
oc rollout status deployment/agent-runtime-server \
  -n agent-runtime-acceptance --timeout=300s
oc rollout status deployment/agent-runtime-server \
  -n agent-runtime --timeout=300s
```

De daadwerkelijk draaiende productie-image staat in:

```bash
oc get deployment agent-runtime-server -n agent-runtime \
  -o jsonpath='{.spec.template.spec.containers[0].image}{"\n"}'
```

## Handmatige synchronisatie

Wanneer Argo CD niet beschikbaar is, renderen en toepassen dezelfde overlays rechtstreeks:

```bash
oc apply -k deploy/acceptance
oc rollout status deployment/agent-runtime-server \
  -n agent-runtime-acceptance --timeout=300s

oc apply -k deploy/production
oc rollout status deployment/postgres -n agent-runtime --timeout=300s
oc rollout status deployment/agent-runtime-server \
  -n agent-runtime --timeout=300s
```

De overlay verwijst altijd naar een immutable image die al in GHCR staat.

## Productiecontrole

```bash
curl -fsS https://agent-runtime.vdzonsoftware.nl/healthz
curl -fsS -o /dev/null -w '%{http_code}\n' \
  https://agent-runtime.vdzonsoftware.nl/
oc get pods -n agent-runtime
oc get application agent-runtime -n argocd \
  -o jsonpath='{.status.sync.status} {.status.health.status}{"\n"}'
```

Een geslaagde uitrol heeft `Synced Healthy`, een `1/1` ready serverpod, `{"status":"UP"}` op
`/healthz` en HTTP 200 op de monitor.

## Probes en metrics

- liveness: `/actuator/health/liveness`;
- readiness: `/actuator/health/readiness`;
- publieke routecheck: `/healthz`;
- Prometheus: `/actuator/prometheus`;
- monitor: `/`.

De server draait non-root, zonder Linux-capabilities, met CPU-/geheugenlimieten en graceful
shutdown. PostgreSQL heeft een eigen serviceaccount en persistente volumeclaim.

## Databasebackups

Productie maakt iedere nacht om 02:17 UTC een PostgreSQL custom-format dump. De job controleert de
dump met `pg_restore --list`, schrijft een SHA-256-bestand en publiceert beide bestanden via een
atomische rename. Backups ouder dan veertien dagen worden verwijderd.

Een restore-oefening gebruikt een lege afzonderlijke database, verifieert eerst de SHA-256 en start
dezelfde serverversie tegen de herstelde database. De oefening controleert Flywaystatus,
idempotente jobopvraging en succesvolle resultaatsmokes.

## Rollback

Herstel bij een applicatiefout door een nieuwe, gerepareerde immutable release via dezelfde
CI-keten te publiceren. Wanneer terugkeer naar een oudere server noodzakelijk is, worden writers
gestopt en wordt een backup van vóór de incompatibele migratie naar een nieuwe database hersteld.
De actieve productiedatabase krijgt geen handmatige neerwaartse Flywaymigratie.

## Lokale workerinstallatie

De macOS-installer kopieert de gebouwde worker-JAR naar
`work/installed-worker/worker-<sha256>.jar` en laat de LaunchAgent dat bestand starten.
Deze installatiebestanden worden nooit overschreven: een nieuwe Maven-build of `clean`
mag geen classes verwijderen uit een nog draaiende JVM. Oude installatiebestanden
blijven staan zolang een eerder gestarte worker ze kan gebruiken. Installeer een
nieuwe versie wanneer actieve jobs zijn afgerond; `install` herstart de worker.

Controleer dit gedrag met `bash deploy/macos/test-immutable-worker-jar.sh`.

De Linux-installer `deploy/linux/install-worker-service.sh` gebruikt dezelfde immutable JAR-map en
start de worker als systemd-user-service. Het account heeft linger nodig om bij het opstarten te
starten en dezelfde UID als de user in de execution-image; zie de README.

## Ophalen van immutable serverimages

De releasepipeline pint de server op `sha-<commit>`. De deployment gebruikt daarom
`IfNotPresent`: een al gecontroleerde, lokaal aanwezige immutable image hoeft bij
een herstart niet opnieuw via GHCR te worden opgehaald. Dat voorkomt afhankelijkheid
van registry-/IPv6-bereikbaarheid voor een reeds gecachete release.

## Snelle CI en onafhankelijke execution-versies

De verificatiejob test gewijzigde onderdelen en bouwt de serverimage één keer.
`Dockerfile.runtime` verpakt daarbij de JAR die Maven `verify` al
heeft gebouwd en getest: er draait geen tweede Maven-build binnen Docker. De volledige
`Dockerfile` blijft beschikbaar voor lokale builds uit broncode. Pas na
alle controles publiceert dezelfde job het geladen Docker-resultaat onder `sha-<commit>`.
De server blijft `linux/amd64`; de execution-image bouwt op `ubuntu-24.04-arm` en `ubuntu-24.04`, zonder QEMU.
Beide hebben een eigen GitHub Actions Docker-cache met `mode=max` voor hun tool- en runtimelagen.
Maven buiten Docker gebruikt daarnaast de bestaande setup-java-cache.

De execution-image krijgt `tree-<git-tree-id van execution-images>`. Een bestaande tag
wordt hergebruikt bij server-, worker- en documentatiewijzigingen. De `main`-alias wordt
alleen bijgewerkt als de broncommit nog de actuele main is. De releasecommit schrijft de
immutable referentie naar `deploy/execution-image.txt`; gebruik die als `AR_EXECUTION_IMAGE`
om een worker vast te zetten. Bestaande workers blijven met `main` werken en controleren
bij iedere job de registry. Een execution-only release verandert de serverimage-pin niet.

Codex, Claude, Playwright, Flutter, Vibe en de OpenShift CLI zijn expliciet gepind in
`execution-images/Dockerfile`. Werk die versies bewust bij via een commit; dat verandert
de execution-versie. OS-pakketten en basisimages worden bij een koude build opnieuw
opgehaald. Voor een bewuste refresh van die lagen: verwijder de bijbehorende Actions-cache
en wijzig een buildinput (bijvoorbeeld een gepinde versie). Alleen opnieuw uitvoeren van
een workflow vervangt een bestaande immutable execution-tag niet.

Gebruik de Actions job/step-tijden om koude en warme builds te vergelijken. Noteer
wachtrijtijd afzonderlijk. De eerste build vult de cache en is daarom geen maatstaf
voor de snelheid van volgende builds. De native ARM-runner is de standaard publieke
GitHub-runner; er is geen betaalde grotere runner ingesteld.

De serverselectie vergelijkt bovendien met de huidige GitOps-serverpin. Daardoor kan een
nieuwere documentatie- of workerpush een nog niet gedeployde serverwijziging niet verliezen.

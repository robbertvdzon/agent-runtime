# Agent Runtime

Agent Runtime is een gedeeld platform voor duurzame AI-agentuitvoering. Geautoriseerde applicaties
dienen jobs in bij de server op OpenShift. Een worker op een MacBook haalt passende jobs via
uitgaande HTTPS-long-polling op en voert Codex, Claude of Mistral Vibe uit in een geïsoleerde Dockercontainer. De
laptop hoeft niet vanaf internet bereikbaar te zijn.

De runtime ondersteunt:

- `APPLICATION_WORK`: een complete prompt uitvoeren en een betrouwbaar JSON-resultaat plus
  artifacts teruggeven;
- `REPOSITORY_WORK`: een bestaande, door de consumer aangemaakte branch van een geregistreerde
  Git-repository aanpassen, repositorygestuurd verifiëren, zo nodig door dezelfde agent laten
  herstellen en alleen groen door de worker committen en normaal pushen;
- `MOCKED`: dezelfde job- en resultaatketen server-side uitvoeren in lokale en
  acceptatieomgevingen.

Acceptatie is bewust volledig van laptopworkers geïsoleerd: de server accepteert daar uitsluitend
provider `MOCKED` en stelt de worker-API niet beschikbaar. Codex en Claude zijn alleen lokaal en in
productie inzetbaar.

De server beheert queue, idempotentie, attempts, leases, heartbeats, fencing, retries, harde
deadlines, events, transcripten, JSON-schemavalidatie, resultaten, attachments en artifacts. De
nieuwe `/v2`-API voegt hervatbare streaminguploads en -downloads, filesystemobjectopslag,
leverancier/model/mode/task-dimensies, usage, tarieven, abonnementstoerekening en SSE-events toe.
Consumenten leveren alleen de technische opdracht en verwerken de terminale uitkomst in hun eigen
domein.

Product Factory, HKH Autopilot, HKH, PvdD en Personal News Feed hebben ieder een geïsoleerde tenant.
Software Factory is de enige gewone consument met `REPOSITORY_WORK`. De HKH-consumenten hebben elk
een eigen bearercredential en mogen alleen projectcredentials onder respectievelijk
`HKH_AUTOPILOT__...` en `HKH__...` selecteren.

## Onderdelen

- `agent-runtime-contracts`: Kotlin-contracttypen en OpenAPI 3.1;
- `agent-runtime-server`: Spring Boot/Spring Modulith-control plane met Flyway, PostgreSQL/H2,
  management-API en ingebedde Flutter Web-monitor;
- `agent-runtime-worker`: Kotlin-worker voor Codex, Claude, Dockeruitvoering, projectcredentials en
  gecontroleerde Git-publicatie;
- `execution-images`: execution-image (ARM64 en AMD64) met agent-CLI's, browser, buildtools,
  OpenShift/Kubernetes-CLI's en databaseclients;
- `monitor-ui`: responsive Flutter Web-beheerinterface;
- `deploy`: Kustomize-overlays, Argo CD Applications, Sealed Secrets, PostgreSQL en backups.

## Lokaal bouwen en starten

Java 21, Maven 3.9 en Flutter 3.44.6 zijn vereist voor de volledige build. Dezelfde exacte
Flutterversie draait in CI zodat de applicatiebundle en ingebedde release-assets reproduceerbaar
blijven. Alleen de door de Flutter-SDK per platform geleverde CanvasKit-WASM-binaries vallen buiten
de bytevergelijking; de webbuild en containerbuild testen die bestanden wel.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
cd monitor-ui
flutter test
cd ..
bash monitor-ui/tool/build_and_sync.sh
mvn -B --no-transfer-progress clean verify
java -jar agent-runtime-server/target/agent-runtime-server-0.1.0-SNAPSHOT.jar
```

De lokale server gebruikt H2 en de `local-...`-tokens uit `application.yml`. Open
`http://localhost:8080`, kies de ingeklapte beheertoken-noodroute en gebruik
`local-admin-token`. Productie gebruikt Google-login.

## Worker op een nieuwe MacBook

De macOS-worker draait als LaunchAgent onder de ingelogde gebruiker. Hij start bij het inloggen,
wordt na een fout opnieuw gestart en schrijft naar `work/logs`.

### Benodigdheden

Installeer JDK 21, Maven, Docker Desktop en minimaal één ondersteunde agent-CLI:

```bash
brew install --cask temurin@21 docker-desktop
brew install maven
```

Start Docker Desktop en controleer de installatie:

```bash
/usr/libexec/java_home -v 21
mvn --version
docker info
```

Clone deze repository op een vaste plek. De LaunchAgent bewaart absolute paden naar de checkout.

### Providercredentials

Meld Codex lokaal aan wanneer deze worker Codex aanbiedt:

```bash
codex login
codex login status
```

Maak voor Claude een langlevende OAuth-token vanuit het Claude-abonnement:

```bash
claude auth login
claude auth status
claude setup-token
```

Codex gebruikt in de container `~/.codex/auth.json`. Zet daarom
`cli_auth_credentials_store = "file"` in `~/.codex/config.toml` wanneer de CLI anders alleen de
macOS-keychain gebruikt. Zet de uitvoer van `claude setup-token` als `AR_CLAUDE_OAUTH_TOKEN` in
`properties.env`. Dit is een OAuth-token van het Claude-abonnement en geen Anthropic API-key.
Een map via `AR_CLAUDE_CREDENTIALS_DIR` blijft beschikbaar als fallback op systemen waar de
Claude-login daadwerkelijk in bestanden staat. Alleen `~/.claude` mounten werkt op macOS niet
betrouwbaar, omdat de actuele login normaal in de Keychain staat. Behandel tokens en bestanden als
wachtwoorden en commit ze nooit.

### `properties.env`

Een worker-only laptop gebruikt één lokaal configuratiebestand voor de worker:

```bash
cp properties.worker.env.example properties.env
chmod 600 properties.env
```

```dotenv
AR_SERVER_URL=https://agent-runtime.vdzonsoftware.nl
AR_WORKER_ID=voornaam-macbook
AR_WORK_ROOT=work/worker
AR_WORKER_TOKEN=<productieworkertoken>
AR_CODEX_CREDENTIALS_DIR=/Users/<account>/.codex
AR_CODEX_MODELS=gpt-6-astra,gpt-6-sol,gpt-6-luna,gpt-5.6-sol
AR_CLAUDE_OAUTH_TOKEN=<uitvoer-van-claude-setup-token>
AR_CLAUDE_MODELS=claude-sonnet-5-5,claude-opus-5-5,claude-sonnet-5,claude-opus-5
```

`properties.env` staat in `.gitignore`, is een regulier bestand met mode `0600` en bevat ook alle
eventuele `AR_REPOSITORY_<ALIAS>_URL`-instellingen. Paden zijn absoluut; `~` en `$HOME` worden niet
uitgebreid. De Claude OAuth-token heeft voorrang op `AR_CLAUDE_CREDENTIALS_DIR`. Verwijder de
providerregel voor een provider die deze worker niet aanbiedt.

Een Codex-login is tien dagen geldig. Jobs krijgen een wegwerpkopie en kunnen hem dus niet blijvend
vernieuwen. Met `AR_CODEX_LOGIN_REFRESH=true` doet de worker dat zelf na vijf dagen, zonder
modelaanroep. Zet dit alleen aan als geen ander programma of andere worker dezelfde login gebruikt,
dus niet voor je eigen `~/.codex`. Zie het [runbook](docs/runbook.md#codex-login-van-een-worker).
De v2-worker adverteert uitsluitend modellen uit `AR_CODEX_MODELS`, `AR_CLAUDE_MODELS` en `AR_MISTRAL_MODELS`; zonder
die expliciete lijst claimt hij voor die provider geen v2-job. De Runtime kiest nooit een fallbackmodel.

`AR_EXECUTION_IMAGE` hoeft niet te worden ingesteld. De standaard is
`ghcr.io/robbertvdzon/agent-runtime-execution:main`; de worker gebruikt bij iedere job
`docker run --pull always`.

#### Mistral voor HKH

Mistral is beschikbaar via `/v2` voor uitsluitend tenant `hkh`, `APPLICATION_WORK`,
`STRUCTURED_GENERATION` en `SUBSCRIPTION`. Andere tenants, repositorywerk en API-fallback
zijn uitgesloten. De consumer kiest `vendorId=mistral`, `model=glm-5-3`, `mode=SUBSCRIPTION`.
HKH krijgt de combinatie via `/v2/execution-options` zodra een geschikte worker registreert.
Bestaande HKH-keuzes voor Codex/Claude blijven beschikbaar; de runtime kiest geen ander model.

Configureer in het lokale `properties.env` (mode 0600):

```dotenv
AR_MISTRAL_API_KEY=<key-van-het-Vibe-abonnement>
AR_MISTRAL_MODELS=glm-5-3
```

Vibe gebruikt ook voor abonnementsgebruik een API-key. Gebruik de key van de bestaande
Vibe-abonnementslogin; de runtime kan aan een key niet zien hoe Mistral hem factureert.
De key gaat uitsluitend als environmentvariable naar de geselecteerde executioncontainer;
geen persoonlijk Vibe-profiel, Keychain, MCP-configuratie of sessiehistorie wordt gemount.
De key wordt geredigeerd en in resultaten/artifacts geblokkeerd. De server ontvangt hem niet.
Een worker met uitsluitend deze Mistral-configuratie kan zonder Codex- of Claude-credentials starten.

Het execution-image bevat Vibe **3.0.2** en een eigen adapter. Die begrenst model-output op
65.536 tokens, de sessie op 3.500.000 tokens en 60 modelbeurten, en gebruikt de harde jobdeadline.
Een `post_agent`-hook bewaart het expliciete conceptantwoord voordat een CLI-slotmelding het
kan vervangen. De adapter normaliseert uitsluitend een volledig JSON-codeblok en valideert JSON
en het volledige responseschema. Bij fouten volgen maximaal drie afzonderlijke Vibe-herstelruns
via hetzelfde model en abonnement, elk maximaal 60 seconden en twee modelbeurten. Alle tools
zijn daarbij uitgeschakeld; de herstelrun krijgt alleen het concept, schema en validatieregels,
in een lege werkdirectory. Geldige velden blijven waar het schema dit toelaat behouden.
Onderzoek en herstel delen de harde jobdeadline en het gemeten budget van 3.500.000 tokens.
Een ontbrekend antwoord of een uitvoeringsfout start geen nieuw onderzoek. Servervalidatie
blijft verplicht. De adapter ondersteunt alleen GLM-5.3.

`mistral.phase` toont onderzoek en herstel in het transcript. `mistral.diagnostic` bewaart per run
de fase, exitcode, bekende Vibe-eindstatus, bekende providerfoutcode/HTTP-status en een vaste
foutcategorie. Stderr wordt tijdelijk begrensd gelezen voor classificatie, maar nooit als tekst
gepubliceerd. Ruwe reasoning, configuratie en onbekende foutteksten worden niet opgeslagen.
Concepten blijven tijdens herstel begrensd in de attemptdirectory; ze worden niet als geslaagd
resultaat gepubliceerd. Na succes wordt het tijdelijke concept verwijderd. Diagnostiek en
verbruik blijven via de bestaande runtime-events beschikbaar nadat de worker de directory opruimt.

Verbruik wordt per voltooide modelaanroep uit het Vibe-journal gelezen, inclusief afgekeurde
antwoorden en herstelbeurten. De export bevat niet betrouwbaar de som daarvan. Er zijn geen
Mistral-tarieven toegevoegd; onbekende kosten blijven onbekend. Zichtbare tekst en toolactiviteit
komen in het transcript; ruwe reasoning en exportconfiguratie worden niet doorgestuurd.
Bij een Vibe-upgrade moeten het journalformaat, de hook, outputextractie en usage opnieuw worden
getest. `execution-images/test-mistral-agent.py` draait ook in CI.

#### Parallelle slots en lokale transcriptie

De worker voert meerdere v2-jobs tegelijk uit, met een eigen limiet per jobklasse zodat korte
applicatiejobs nooit achter lange repositoryjobs wachten:
`AR_WORKER_APPLICATION_SLOTS` (standaard 6), `AR_WORKER_REPOSITORY_SLOTS` (2) en
`AR_WORKER_TRANSCRIPTION_SLOTS` (1). De server kent de som als `maxConcurrency`.
Een klasse kan 0–256 slots hebben; de som moet 1–256 zijn. De defaults blijven 6/2/1.
Met `AR_WORKER_PROVIDER_LIMITS=openai=2,anthropic=2,mistral=2` begrens je per worker
het aantal gelijktijdige jobs van iedere vendor, over alle modellen en jobklassen samen.
Niet genoemde vendors gebruiken de vrije totale capaciteit. Deze caps verdelen capaciteit;
ze zijn geen accountquota en reserveren geen CPU of geheugen. Verhoog parallelisme pas na meting.

Consumenten kunnen limietwaarnemingen tijdens uitvoering uit `/v2/jobs/{jobId}/events`
of de SSE-stream lezen, inclusief attempt-ID, limiettype en beschikbaar reset-/retryadvies.
`GET /v2/jobs/{jobId}/usage` levert verbruik in iedere jobstatus, ook bij fouten en annulering.
Zie [Providerlimieten en capaciteit](docs/providerlimieten-en-capaciteit.md) voor het contract,
de beperkingen van providerinformatie en de aansluitpunten voor HKH-capaciteitstests.

`LOCAL`-transcriptie draait whisper.cpp direct op de Mac (Metal), niet in Docker:

```bash
brew install whisper-cpp ffmpeg
mkdir -p ~/.cache/whisper
curl -L -o ~/.cache/whisper/ggml-large-v3-turbo.bin https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo.bin
```

Zet daarna `AR_WHISPER_MODELS=large-v3-turbo=/Users/<account>/.cache/whisper/ggml-large-v3-turbo.bin`
in `properties.env`. De worker adverteert `local/large-v3-turbo/LOCAL` voor `TRANSCRIPTION` alleen
wanneer `whisper-cli`, `ffmpeg` en het modelbestand aanwezig zijn.

Een worker-only laptop gebruikt geen `secrets.env`. Het bestand `secrets.env` in een
deploymentcheckout is uitsluitend de lokale bron voor OpenShift-serversecrets.

### `project-credentials.env`

Maak in de repositoryroot een `project-credentials.env` wanneer jobs projectgebonden environment
variables gebruiken:

```dotenv
HKH__ACCEPTANCE_BASE_URL=https://acceptance.example.nl
HKH__ACCEPTANCE_USERNAME=<gebruikersnaam>
HKH__ACCEPTANCE_PASSWORD=<wachtwoord>
```

```bash
chmod 600 project-credentials.env
```

Namen volgen `PROJECT__NAAM`. De worker publiceert alleen de namen aan de server en injecteert per
attempt uitsluitend de expliciet aangevraagde subset. Waarden komen niet in de serverqueue of
catalogus. OpenShift-toegang wordt als Base64-kubeconfig opgeslagen, zodat de job hem binnen de
container kan materialiseren. Een service op de laptop gebruikt vanuit Docker
`host.docker.internal` in plaats van `localhost`, bijvoorbeeld in een database-URL.

De worker behandelt keys met onder meer `PASSWORD`, `TOKEN`, `SECRET`, `KEY`, `KUBECONFIG` of
`CREDENTIALS` als gevoelig. Een database-URL met userinfo of een gevoelige queryparameter is ook
gevoelig. Alleen geselecteerde gevoelige waarden worden in resultaten en artifacts geblokkeerd;
gewone configuratie zoals usernames, schema's, URL's zonder credentials en booleans mag terugkomen.

### Bouwen en installeren

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B --no-transfer-progress clean package
./deploy/macos/install-worker-launch-agent.sh check
./deploy/macos/install-worker-launch-agent.sh install
```

De installer valideert Java, Docker, de worker-JAR, providercredentials en bestandsrechten. Een
bestaande installatie met de oude tweebestandsconfiguratie wordt eenmalig omgezet met:

```bash
./deploy/macos/install-worker-launch-agent.sh migrate
```

### Status, logs en beheer

```bash
launchctl print gui/$(id -u)/nl.vdzon.agent-runtime.worker
tail -F work/logs/worker.log work/logs/worker-error.log
```

De worker staat ook op de pagina **Workers** van de
[productiemonitor](https://agent-runtime.vdzonsoftware.nl). `Capaciteit 0/1` betekent beschikbaar;
`1/1` betekent dat de worker een job uitvoert.

Na een worker-code-update bouw je opnieuw en voer je `install` opnieuw uit. Een nieuwe
execution-image wordt automatisch voor de eerstvolgende job gecontroleerd en opgehaald.

```bash
launchctl kickstart -k gui/$(id -u)/nl.vdzon.agent-runtime.worker
launchctl bootout gui/$(id -u)/nl.vdzon.agent-runtime.worker
./deploy/macos/install-worker-launch-agent.sh uninstall
```

## Worker op een Linux-server

Een Intel- of AMD-server met Ubuntu Server kan dezelfde worker draaien. Docker Engine draait
daar zonder virtuele machine en de worker start als systemd-user-service bij het opstarten,
zonder dat iemand inlogt.

### Eenmalige hostinrichting

`deploy/linux/setup-host.sh` installeert Docker Engine, JDK 21 en Maven, maakt het
serviceaccount `agentruntime` aan, zet linger aan en zorgt dat een dichte laptopklep de machine
niet laat sluimeren. Kopieer het script naar de server en voer het daar één keer uit:

```bash
sudo bash setup-host.sh
```

Het serviceaccount krijgt UID 1001, gelijk aan de user `agent` in de execution-image. Docker
Desktop op macOS verbergt bestandseigenaren voor de container, Docker Engine op Linux niet. De
worker schrijft secrets en werkmappen owner-only weg, dus bij een andere UID kan de container
ze niet lezen. De installer controleert dit bij `check` en `install`.

### Configureren, bouwen en installeren

Log in als `agentruntime` en clone de repository op een vaste plek. Providercredentials en
`properties.env` werken zoals op macOS; gebruik een eigen `AR_WORKER_ID` en absolute paden
onder `/home/agentruntime`. Stem de slots af op de machine: iedere container mag 8 GB en vier
cores gebruiken.

```bash
mvn -B --no-transfer-progress -pl agent-runtime-worker -am clean package
./deploy/linux/install-worker-service.sh check
./deploy/linux/install-worker-service.sh install
```

### Status, logs en beheer

```bash
systemctl --user status agent-runtime-worker
tail -F work/logs/worker.log work/logs/worker-error.log
systemctl --user restart agent-runtime-worker
./deploy/linux/install-worker-service.sh uninstall
```

Lokale transcriptie met whisper.cpp is op Linux niet ingericht; laat `AR_WHISPER_MODELS` leeg.

## API

Het externe contract staat in
[`agent-runtime-v2.yaml`](agent-runtime-contracts/src/main/resources/openapi/agent-runtime-v2.yaml)
en gebruikt `/v2`. De eerdere `/v1`-API is verwijderd; die routes antwoorden met `404`. Iedere AI-job kiest expliciet `vendorId`, `model`, `mode` en `taskType`; er is
geen model-fallback. `STRUCTURED_GENERATION` retourneert altijd een klein JSON-object. Grote tekst,
markdown, audio en andere bestanden lopen vooraf via `POST /v2/uploads`, hervatbare `PATCH`-chunks
en `POST /v2/uploads/{uploadId}/complete`. Een succesvolle `result.json` bevat de metadata en
download-URL's van alle artifacts; de bytes blijven op de objectstore.

Uitvoermodi: `SUBSCRIPTION` (Codex/Claude op een worker), `API` (server-side: `openai` voor
`STRUCTURED_GENERATION`, `TRANSCRIPTION` en `SPEECH_SYNTHESIS`, `elevenlabs` voor
`SPEECH_SYNTHESIS`; keys `AR_OPENAI_API_KEY` en `AR_ELEVENLABS_API_KEY`), `LOCAL` (whisper.cpp op
een worker, alleen `TRANSCRIPTION`) en `MOCK`. De server voert maximaal
`AR_API_EXECUTOR_CONCURRENCY` (standaard 6) API-jobs tegelijk uit. `SPEECH_SYNTHESIS` knipt lange
tekst in stukken, ondersteunt meerdere stemmen via een JSON-invoerobject `text` en levert één MP3
(zie `SpeechSynthesisOptions` in het contract).

Live status, zichtbare agenttekst, toolactiviteit en door een provider geleverde
reasoning-samenvattingen zijn beschikbaar via `GET /v2/jobs/{jobId}/event-stream` (SSE). Verborgen
chain-of-thought is geen onderdeel van het contract. Usage en kosten staan per job in het resultaat
en geaggregeerd onder `/v2/usage/summary` en `/v2/management/usage/summary`.
Consumers lezen exacte beschikbare combinaties via `GET /v2/execution-options` en uitsluitend
toegestane v2-workerkeynamen via `GET /v2/environment-keys`. Software Factory leest de
toegestane repositoryaliases en actuele workerbeschikbaarheid via `GET /v2/repository-aliases`;
deze route geeft nooit repository-URL's of credentials terug. Buiten productie kan een afzonderlijk
`AR_TEST_CONTROL_TOKEN`, zonder consumer-, worker- of adminrechten, gerichte fixtures onder
`/v2/test-control/mocks` beheren. Productie bevat dit secret en deze API niet.

Een v2-repositoryjob bevat `repositoryCheckout.alias`, de reeds bestaande remote `branch` en
`publicationMode`. Software Factory maakt de storybranch en de ene pull request; Agent Runtime
maakt voor v2 geen branch of PR. Iedere attempt gebruikt een verse clone. De agent ziet `.git`
read-only en alleen de worker kan na veiligheidscontroles één commit naar exact dezelfde branch
pushen. Het gevalideerde AI-resultaat blijft in `result` staan; alias, begin-SHA, eventuele
commit-SHA en `NONE`, `NO_CHANGES` of `PUSHED` staan afzonderlijk in `repositoryResult`.

Een muterende repositoryjob kan `verification.mode=REPOSITORY_CONFIG` aanvragen. De worker leest
dan uitsluitend `.factory/verification.yaml` uit de checkout; de consumer kan geen commando's
meesturen. Rode commando's worden binnen dezelfde worktree aan dezelfde agent teruggegeven tot de
aangevraagde herstelgrens. Alleen `PASSED` of volledig niet-relevante (`SKIPPED`) verificatie mag
worden gepubliceerd. Bij blijvend rood blijft het gevalideerde AI-resultaat samen met begrensd,
geredigeerd commandobewijs via het resultaatendpoint beschikbaar, terwijl de job terminal `FAILED`
is. Een lege diff blijft `NO_CHANGES` zonder `verificationResult`.

Belangrijkste consumentenroutes:

- `POST /v2/uploads` met de bijbehorende `PATCH`- en `complete`-routes;
- `POST /v2/jobs` en `GET /v2/jobs/{jobId}`;
- `GET /v2/jobs/{jobId}/events` en `GET /v2/jobs/{jobId}/event-stream`;
- `GET /v2/jobs/{jobId}/result` en `GET /v2/jobs/{jobId}/attempts`;
- `POST /v2/jobs/{jobId}/cancel`;
- `GET /v2/execution-options` en `GET /v2/environment-keys?project=PROJECT`.

Tenant, toegestane jobsoort, vendor-, model- en projectprefixpolicy volgen uit het
authenticatietoken. Invoerbestanden worden vooraf geüpload en outputartifacts zijn echte bestanden;
de bytes lopen via afzonderlijke beveiligde routes.

Zie [Jobs en uitvoering](docs/jobs-en-uitvoering.md) voor het volledige gedrag van beide
jobsoorten, credentials, taakdirectory, outputvalidatie en retries.

## Beheerinterface

De Flutter-monitor wordt uit dezelfde server-JAR geleverd. Hij toont actieve jobs, wachtrij,
afgeronde jobs, workers en jobdetails met prompt, outputpogingen, transcript, inputattachments en
artifacts. De pagina **Gebruik & kosten** toont één periodefilter voor alle projecten, totalen, een
projectranglijst en projectdetails met een dag-/weektijdlijn en modelgebruik. API-kosten en
geschatte abonnementswaarde blijven herkenbaar, met filters voor API, abonnement of beide. Afbeeldingen worden inline weergegeven en blijven downloadbaar. De monitor gebruikt in
productie Google-login met een server-side e-mailallowlist en heeft een ingeklapte
beheertoken-noodroute.

Zie [Verbruiksregistratie](docs/verbruiksregistratie.md) voor de verwerking van
tokens bij mislukte en afgebroken uitvoeringen en de betekenis van onbekend of
gedeeltelijk geregistreerd verbruik. [Abonnementsgebruik meten](docs/abonnementsgebruik.md)
beschrijft de gemeten accountpercentages en de instellingen op workers.

De monitorbuild gebruikt geen service-worker. De appbundle heeft per inhoud een nieuwe
bestandsnaam; uitsluitend dat content-gehashte bestand wordt immutable gecachet. Alle API-GET's
hebben daarnaast een cache-buster en de server antwoordt daarop met `no-store`. Een kill-switch
ruimt oude Flutter-service-workers en hun caches op. Een open monitor controleert iedere dertig
seconden `version.json` en herlaadt zichzelf wanneer een nieuwere frontend live staat.

## CI en productie

Een push naar `main` start repositoryverificatie voor Flutter, Maven, Docker en beide
Kustomize-overlays. Na alle controles bouwt en publiceert de verificatiejob de serverimage één keer
(`linux/amd64`), met een persistente Docker-laagcache. Daarbij verpakt `Dockerfile.runtime`
de al door Maven geteste JAR, zonder opnieuw dependencies te downloaden of te compileren.
De execution-image wordt per architectuur native gebouwd: `linux/arm64` op `ubuntu-24.04-arm`
voor Apple Silicon en `linux/amd64` op `ubuntu-24.04` voor Intel-servers. Beide worden als één
manifest gepubliceerd, zodat iedere worker dezelfde tag gebruikt. De immutable versie
`tree-<git-tree-id van execution-images>` staat los van serverreleases: een architectuur
waarvan de tag al bestaat, wordt niet opnieuw gebouwd. `main` blijft de compatibele standaard voor workers;
`deploy/execution-image.txt` legt de immutable versie vast voor expliciete
`AR_EXECUTION_IMAGE`-configuratie en rollback. De vervolgworkflow pint alleen een nieuw
gepubliceerde serverimage voor Argo CD.

Controles worden geselecteerd op basis van wijzigingen sinds de laatste geslaagde
pushverificatie, zodat wijzigingen uit afgebroken runs niet verloren gaan. PR's worden
tegen hun doelbranch gecontroleerd. Een handmatige verificatie draait alle controles.
De serverimage uit een PR wordt niet gepubliceerd en schrijft niet naar de releasecache.
Zie [deployment en operatie](docs/deployment-en-operatie.md) voor cache- en versiebeheer.

## Documentatie

- [Jobs en uitvoering](docs/jobs-en-uitvoering.md)
- [Providerlimieten en capaciteit](docs/providerlimieten-en-capaciteit.md)
- [Abonnementsgebruik meten](docs/abonnementsgebruik.md)
- [Architectuur en beveiliging](docs/architectuur-en-beveiliging.md)
- [Beheerinterface](docs/beheerinterface.md)
- [Deployment en operatie](docs/deployment-en-operatie.md)
- [Runbook](docs/runbook.md)
- [Specificatie uitbreidbare AI-runtime](docs/specificatie-uitbreidbare-ai-runtime.md)

## Ollama via Codex CLI

Ollama is een zelfstandige v2-provider (`vendorId: ollama`, `mode: API`) voor
`APPLICATION_WORK` / `STRUCTURED_GENERATION`. De Mac-worker draait Codex in het
execution-image en benadert de Ollama Responses-API op de host; er zijn geen OpenAI-
credentials nodig. De bestaande `local`/`LOCAL`-transcriptieroute blijft apart.
HKH heeft deze provider standaard in zijn allowlist; bestaande modelkeuzes veranderen niet.

Configureer in de owner-only `properties.env` op de worker:

```dotenv
AR_OLLAMA_MODELS=qwen3.5:35b
AR_OLLAMA_BASE_URL=http://host.docker.internal:11434/v1
AR_OLLAMA_CONTEXT_WINDOW=65536
AR_WORKER_PROVIDER_LIMITS=ollama=1
```

Voeg bij bestaande providerlimieten `ollama=1` toe aan de kommagescheiden lijst.
Ollama moet dezelfde contextcapaciteit hebben, het lokale model moet vooraf zijn
gedownload en Docker moet de host-API kunnen bereiken. De worker moet na configuratie
of JAR-wijziging via `deploy/macos/install-worker-launch-agent.sh install` worden herstart,
na afronding van actieve jobs. Controleer daarna de runtimecatalogus: HKH kan Ollama
voor onderzoek en/of schrijven kiezen. Begin met een beperkt HKH-tekstbudget.

Zie [lokale modellen](local-models/README.md) voor modelkeuze en proefopzet.

## ChatGPT via OAuth-MCP

De afzonderlijke, optionele [MCP-koppeling](docs/mcp-koppeling.md) laat ChatGPT status lezen en
Codex/Claude-opdrachten starten. Robberts assistent houdt zijn eigen koppeling voor persoonlijke
gegevens. Codewerk gebruikt een geïsoleerde werkbranch en de bestaande repositorycontroles.

## Native sessiebediening

De zelfstandige, met wederzijdse TLS beveiligde REST-adapter voor native Codex-/Claude Code-sessies staat in [native-sessions](native-sessions/README.md). De bestaande Runtime-jobdienst blijft afzonderlijk bestaan.

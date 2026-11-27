# Jobs en uitvoering

Agent Runtime voert twee soorten asynchrone jobs uit. `APPLICATION_WORK` levert een zelfstandig
AI-resultaat op. `REPOSITORY_WORK` laat een agent een vooraf geregistreerde Git-repository
wijzigen en laat de worker de wijziging committen en publiceren.

## Aanvraag

Een consument maakt een job met `POST /v2/jobs`. Het contract staat in
[`agent-runtime-v2.yaml`](../agent-runtime-contracts/src/main/resources/openapi/agent-runtime-v2.yaml);
er is geen andere API-versie. De server weigert onbekende velden.

```json
{
  "idempotencyKey": "product-session-action-123",
  "jobKind": "APPLICATION_WORK",
  "taskType": "STRUCTURED_GENERATION",
  "execution": {"vendorId": "openai", "model": "gpt-5.6-sol", "mode": "SUBSCRIPTION"},
  "input": {
    "instruction": "Lees de opdracht uit invoerobject prompt en retourneer JSON volgens het schema.",
    "objects": [
      {"objectId": "0b6f0c1e-5f0e-4d43-9c0a-0f6a1d2b3c4d", "name": "prompt", "role": "PROMPT"}
    ]
  },
  "output": {
    "resultSchema": {
      "type": "object",
      "required": ["answer"],
      "properties": {"answer": {"type": "string"}}
    },
    "artifacts": [
      {"name": "screenshot", "required": false, "mimeTypes": ["image/png"], "maxBytes": 5242880}
    ]
  },
  "executionTimeoutSeconds": 3600,
  "environmentKeys": ["PF__TEST_USERNAME", "PF__TEST_PASSWORD"]
}
```

`idempotencyKey`, `jobKind`, `taskType`, `execution`, `input` en `output` zijn verplicht. De
aanvraag kan verder een harde uitvoeringstime-out, environmentkeynamen, een `reasoning`-niveau en
jobsoortspecifieke repositorygegevens bevatten. Grote invoer staat niet in de aanvraag: de
consument uploadt bestanden vooraf via `POST /v2/uploads`, hervatbare `PATCH`-chunks en
`POST /v2/uploads/{uploadId}/complete`, en verwijst er met `input.objects` naar. Dezelfde
idempotency key binnen dezelfde tenant levert dezelfde job terug. Hergebruik met een andere request
geeft een conflict.

De server leidt tenant, toegestane jobsoort, vendor-, model- en projectprefixpolicy af uit het
bearertoken. Attempts, retrylimiet en prioriteit zijn serverwaarden en staan niet in de request.

## `APPLICATION_WORK`

`APPLICATION_WORK` gebruikt één complete opdracht. Een optionele `repositorySnapshot` geeft de agent
read-only context uit een publieke GitHub-repository op een exacte commit-SHA:

```json
{
  "repositorySnapshot": {
    "url": "https://github.com/example/project.git",
    "commitSha": "0123456789abcdef0123456789abcdef01234567"
  }
}
```

De worker doet een detached checkout en verwijdert daarna de remote. De agent kan deze checkout
niet publiceren.

De provider retourneert de kandidaatuitvoer als zijn finale antwoord; het execution-image legt dit
antwoord automatisch in de taakdirectory vast. De worker stuurt de begrensde ruwe tekst naar de
server. De server normaliseert uitsluitend een kaal JSON-document, een JSON-codeblok
of `Here is the JSON:` gevolgd door zo'n codeblok, parseert het resultaat en valideert het volledige
JSON-schema. Bij een afwijzing krijgt dezelfde technische attempt concrete, veilige
validatiefouten. Er zijn maximaal drie duurzame outputpogingen. Een geaccepteerd resultaat wordt
pas definitief nadat alle artifacts zijn geüpload.

## `REPOSITORY_WORK`

`REPOSITORY_WORK` bevat een `repositoryCheckout` met een geregistreerde alias en een remote branch
die de consumer al heeft aangemaakt:

```json
{
  "repositoryCheckout": {
    "alias": "agent-runtime",
    "branch": "software-factory/SF-123",
    "publicationMode": "COMMIT_AND_PUSH"
  },
  "verification": {
    "mode": "REPOSITORY_CONFIG",
    "maxRepairAttempts": 3
  }
}
```

De Software Factory-policy accepteert alleen een server-side allowlist van geregistreerde aliases.
De worker vertaalt een alias via een lokale
`AR_REPOSITORY_<ALIAS>_URL`-instelling naar een repository-URL. De agent wijzigt alleen de worktree
onder `/work`; `.git` is genest read-only gemount en de agent krijgt geen
Git-publicatiecredential. Checkout, commit, push, PR en merge worden uitsluitend buiten de
agentcontainer afgehandeld.

Iedere attempt clonet exact de bestaande remote branch opnieuw. Na de agentuitvoering controleert
de worker Gitmetadata, paden, symlinks, geheime bestandsnamen en bestanden groter dan 20 MB. Bij
een wijziging maakt de worker één commit met een `Agent-Runtime-Job`-trailer en pusht hij normaal,
zonder force, naar exact dezelfde branch. Bij een gelijktijdige remotewijziging volgt
`BRANCH_CHANGED`. Een lege diff is een geldig `NO_CHANGES`-resultaat. Agent Runtime maakt nooit de
storybranch of een pull request; Software Factory is daarvan eigenaar.

Met `verification.mode=REPOSITORY_CONFIG` leest de worker na iedere agentronde de versioned
`.factory/verification.yaml` uit de checkout. Alleen `agentRunnable=true`-commando's waarvan de
`pathPrefixes` de diff raken worden in een aparte run van hetzelfde execution-image uitgevoerd;
de overige commando's krijgen `SKIPPED`. `argv` is een argumentenlijst en wordt nooit via een
shellstring geïnterpreteerd. Een consumer kan geen commando, werkdirectory of timeout meesturen.

Bij rood schrijft de worker het begrensde, geredigeerde bewijs naar
`/job/input/verification-failure.md` en start hij dezelfde agent opnieuw op dezelfde worktree. Het
aantal extra rondes wordt begrensd door `maxRepairAttempts`; `executionTimeoutSeconds` (minimaal
600 bij deze modus) blijft één harde deadline over checkout, alle agent- en verificatierondes en
publicatie. De laatste 300 seconden zijn voor veilige publicatie en resultaatopslag gereserveerd.

Alleen `PASSED` en `SKIPPED` gaan naar commit en push. `FAILED`, `CONFIG_MISSING`, `CONFIG_INVALID`
en `TIMEOUT` publiceren niets en eindigen niet-retrybaar als `FAILED`. Het gevalideerde AI-resultaat
en `verificationResult` worden atomair bewaard en blijven via `GET /v2/jobs/{jobId}/result`
leesbaar. Een lege diff geeft `NO_CHANGES`, voert geen verificatie uit en bevat geen
`verificationResult`. Read-only repositoryagents ondersteunen deze verificatiemodus niet.

Een read-only repositoryagent gebruikt `APPLICATION_WORK`, `taskType=REPOSITORY_AGENT` en
`publicationMode=NONE`. De tijdelijke worktree blijft bruikbaar voor builds en tests, maar wordt
na de attempt weggegooid en nooit gepubliceerd. De worker registreert zijn beschikbare aliases;
claimselectie vereist naast provider, model, mode, tasktype en environmentkeys ook de gevraagde
alias. `GET /v2/repository-aliases` geeft de toegestane namen en actuele beschikbaarheid terug,
nooit URL's of credentials.

Het verplichte `/job/output/result.json` blijft het door de consumer gespecificeerde en
gevalideerde AI-resultaat. Gitbewijs staat afzonderlijk in `repositoryResult`, met alias, branch,
opgehaalde commit, publicatiestatus, eventuele workercommit en diffstatistiek. Voor een push legt
de server eerst duurzaam de gevalideerde output en bedoelde commit vast. Na een onzekere response
controleert de worker de remote commit en rondt dezelfde intentie af of begint veilig opnieuw;
een geslaagde push kan daardoor niet stilzwijgend een tweede commit opleveren.
Wanneer de normale technische-attemptlimiet al is bereikt, mag de server nog een
reconciliatie-attempt plannen. Die voert geen nieuwe AI-run uit: hij bevestigt uitsluitend een
aantoonbaar gepushte commit of eindigt wanneer de commit aantoonbaar niet remote staat.

Verificatiebewijs staat daarnaast in het Runtime-beheerde `verificationResult`: status,
configuratieversie, aantal agentrondes en per commando de argumenten, status, exitcode, duur en een
begrensde outputstaart. Dit veld valt niet onder het consumerschema.

## Projectcredentials

Een laptopworker gebruikt twee lokale bestanden:

```text
properties.env
project-credentials.env
```

`properties.env` bevat de workerconfiguratie en interne credentials, waaronder server-URL,
workertoken, worker-ID, de Claude OAuth-token, providercredentialpaden en repositoryaliases. Een
worker-only laptop heeft geen `secrets.env` nodig. `AR_CLAUDE_OAUTH_TOKEN` bevat de uitvoer van
`claude setup-token`, gebruikt het Claude-abonnement en heeft voorrang op filecredentials uit
`AR_CLAUDE_CREDENTIALS_DIR`.

`project-credentials.env` bevat uitsluitend projectgebonden waarden die een job expliciet kan
selecteren:

```dotenv
HKH__ACCEPTANCE_BASE_URL=https://acceptance.example.nl
HKH__ACCEPTANCE_USERNAME=example-user
HKH__ACCEPTANCE_PASSWORD=example-password
```

Namen volgen `PROJECT__NAAM`. Beide bestanden zijn gitignored, reguliere bestanden zonder symlink
en alleen leesbaar door de eigenaar (`0600`). De worker registreert uitsluitend namen bij de
server. Waarden komen niet in de request, queue, catalogus, events of monitor.

`GET /v2/environment-keys?project=HKH` geeft op basis van de workerregistraties de
voor de consument zichtbare namen, actuele beschikbaarheid, het aantal passende online workers en
`lastSeenAt`. Een job wordt alleen geclaimd
door een worker die alle gevraagde namen heeft geregistreerd.

De v2-uitvoeringscatalogus staat onder
`GET /v2/execution-options?taskType=STRUCTURED_GENERATION`. Iedere entry is één exacte
`vendorId`/`model`/`mode`-combinatie; de catalogus is tenantgefilterd en is nooit een
fallbackmechanisme.

De v2-repositorycatalogus staat onder `GET /v2/repository-aliases`. De serverallowlist bepaalt wat
de Software Factory mag aanvragen; de workeradvertentie bepaalt welke online worker de alias
daadwerkelijk kan uitvoeren. Beide controles moeten slagen.

Per attempt maakt de worker een tijdelijke `/job/secrets/secrets.env` met alleen de geselecteerde
waarden. Het volledige `project-credentials.env` wordt niet gemount. Runtime-, worker- en
Git-publicatiecredentials blijven buiten de agentcontainer. Alleen de authenticatie van de gekozen
AI-provider wordt aan die providercontainer gegeven. De worker blokkeert resultaten en artifacts
waarin een voor deze job geselecteerde gevoelige waarde voorkomt. Gevoeligheid volgt de keynaam
(`PASSWORD`, `TOKEN`, `SECRET`, `KEY`, `KUBECONFIG`, `CREDENTIALS`) en ingebedde authenticatie in
database-URL's. Usernames, schema's, gewone URL's en booleans blijven normale configuratie.

De agent leest de geselecteerde waarden zelf. Tooloutput is onderdeel van de providerconversatie;
daarom verbiedt de vaste instructie `cat`, `od`, `printenv`, shelltracing en vergelijkbare manieren
om `secrets.env` te tonen. Deze instructie en de uitvoercontrole beperken het risico, maar vormen
geen harde isolatie tegen een agent die de leesbare waarden bewust naar de provider stuurt.

Gebruik in projectwaarden `host.docker.internal` in plaats van `localhost` wanneer een service op
de workerlaptop vanuit de execution-container bereikbaar moet zijn.

## Taakdirectory

Iedere echte attempt krijgt deze indeling:

```text
/job/
├── input/
│   ├── prompt.md
│   ├── response-schema.json
│   └── objects/<naam>/content
├── secrets/
│   └── secrets.env
├── docs/
│   └── available-tools.md
└── output/
    ├── result.json
    └── artifacts/
```

`input`, `secrets` en `docs` zijn read-only; `output` is schrijfbaar. Het execution-image bevat
Codex, Claude, Git, JDK 17 en 21 met Maven, Flutter, Node, Python, Bash, Playwright/Chromium,
`oc`/`kubectl` en PostgreSQL-tools.
`available-tools.md` beschrijft de aanwezige commando's en vaste paden.

De worker voegt aan de prompt een technische instructie toe voor de taakdirectory. Deze instructie
verbiedt het kopiëren van waarden uit `/job/secrets/secrets.env` naar providerrequests,
transcripten, resultaten of artifacts. Autorisatie blijft technisch begrensd door serverpolicy,
geselecteerde credentials, mounts en de publicatiegrens van de worker.

## Invoerobjecten en artifacts

Invoer staat als onveranderlijke objecten in de objectstore van de Runtime. De consument uploadt
ieder bestand vooraf met grootte en SHA-256 en geeft het in `input.objects` een logische naam en
een rol; een job bevat maximaal vijftig objecten. De worker downloadt ze naar
`/job/input/objects/<naam>/content`. De opdracht verwijst naar een object wanneer de agent het
moet lezen.

De aanvraag declareert in `output.artifacts` welke bestanden de job mag opleveren, elk met een
logische naam, toegestane MIME-types, een optionele maximale grootte en of het verplicht is. De
agent schrijft een artifact naar `/job/output/artifacts/<naam>`. De worker uploadt alleen
gedeclareerde, directe, reguliere bestanden via de gefencete worker-API. De server koppelt de
onveranderlijke metadata met download-URL aan het jobresultaat. Consumenten en beheerders halen de
bytes via een afzonderlijke beveiligde downloadroute op.

## Redeneerniveau per job

Een job kan met `reasoning: {"effort": "LOW" | "MEDIUM" | "HIGH"}` opgeven hoeveel het model
redeneert voordat het antwoordt. De worker geeft het niveau als `AR_REASONING_EFFORT` aan de
execution-container; `run-agent.sh` zet het voor de Claude-CLI om naar `CLAUDE_CODE_EFFORT_LEVEL`.
Andere engines negeren het veld. Zonder `reasoning` geldt de standaard van de CLI.

`LOW` is bedoeld voor korte, feitelijke gestructureerde antwoorden waar wachttijd telt: bij een
meting op 27 november 2026 besteedde Haiku 5.5 op het standaardniveau ongeveer 26 van de 45 seconden
van een korte HKH-job aan redeneren. De huidige Claude-modellen kunnen redeneren niet helemaal
uitzetten, alleen verlagen. Een server zonder dit veld weigert het (onbekende eigenschap); een
oudere worker negeert het. Rol daarom eerst de server en de worker uit, daarna de consument.

## Attempts, leases en time-outs

Een geschikte worker claimt een job via HTTPS-long-polling. De server maakt een attempt-ID en een
willekeurig fencing token; alleen de hash van het token staat in de database. Iedere mutatie van
een draaiende job vereist het actuele attempt-ID en token.

De standaardlease duurt 120 seconden en wordt met heartbeats vernieuwd. Bij leaseverlies wordt de
attempt `SUSPECTED`; dezelfde worker kan hem binnen het standaardherstelvenster van 30 minuten
terugnemen. Daarna plant de server een retry met begrensde exponentiële back-off. De standaardlimiet
is drie technische attempts.

Bij een expliciet annuleringsverzoek voor een v2-job met een verlopen workerlease
worden job en attempt direct `CANCELLED`. De oude attempt kan daarna geen resultaat
of publicatie meer indienen. Voor een worker met een geldige lease blijft annuleren
coöperatief via de volgende heartbeat; het herstelvenster blijft gelden voor jobs
die niet zijn geannuleerd.

Bij claimen berekent de server een harde `attemptDeadline` uit `executionTimeoutSeconds`. De worker
en server dwingen deze grens onafhankelijk af. Heartbeats, slaapstand en herstel verlengen hem
niet. Na het verstrijken worden verdere voortgang, transcriptdelen, artifacts en resultaten
gefencet. De server registreert `EXECUTION_TIMEOUT` en gebruikt dezelfde technische retrypolicy.

## Status, resultaat en historie

Een job doorloopt `QUEUED`, `WAITING_FOR_WORKER`, `RUNNING` en een terminale status `SUCCEEDED`,
`FAILED` of `CANCELLED`. De consumenten-API levert actuele status, append-only events en na succes
een onveranderlijk JSON-resultaat met artifactmetadata en, bij branchjobs, afzonderlijke
`repositoryResult`-metadata.

De worker publiceert zichtbare prompt-, correctie- en provideruitvoer als append-only
transcriptdelen. De worker en server redigeren bekende bearer- en key/valuepatronen. Verborgen
modelredenering wordt niet opgevraagd of gereconstrueerd.

## Centrale mocks

In `LOCAL` en `ACCEPTANCE` gebruikt uitvoering `mock`/`mock`/`MOCK` een vooraf via
`/v2/test-control/mocks` geregistreerde server-side fixture. De mock doorloopt dezelfde jobopslag,
schemavalidatie en resultaatroutes zonder worker, lease of container. Acceptatie accepteert geen
andere uitvoering en de worker-API retourneert daar not-found. `PRODUCTION` weigert mockuitvoering.

## Uitvoeringstoegang tot applicaties

Jobs mogen uitsluitend expliciet voor TEST, ACCEPTANCE of PREVIEW ingerichte waarden selecteren,
met namen zoals `PF__ACCEPTANCE_AGENT_TOKEN`. Server en worker weigeren productie-, ongescopeerde,
cluster- en sessie-ondertekeningscredentials. Oude namen in een workerbestand worden niet meer
geadverteerd. Zet productiecredentials niet onder een testnaam; provision de testcredential in de
betrokken omgeving. Productietoegang voor begeleid onderzoek blijft buiten de workerconfiguratie.

Alleen `auth.json` (Codex) of `.credentials.json` (Claude) wordt vanuit een tijdelijke, private map
voor providerlogin gemount. Met Claude OAuth wordt geen persoonlijke profielmap gemount. Persoonlijke
historie, hooks, instructies en MCP-configuratie blijven op de host.

## Beperkte PvdD-productieleestoegang

Vanaf 16 september 2026 is uitsluitend `PVDD__PRODUCTION_READ_ONLY_TOKEN` als uitzondering toegestaan.
De PvdD-applicatie dwingt een expliciete lijst leesroutes af; dit is geen gewone productielogintoken.
V2 beperkt selectie tot tenant `product-factory`, `APPLICATION_WORK`, een PvdD-repositorysnapshot en
idempotentiesleutels `pf-product-advisor-*`. Product Factory beperkt de grant aanvullend tot de
PvdD-productadviseur. V1, repositoryjobs en Software Factory krijgen deze uitzondering niet.
Nieuwe productiecredentials blijven standaard verboden. De worker materialiseert en redigeert deze
key zoals andere geselecteerde credentials. Geheime waarden blijven uitsluitend lokaal.

## Mistral Vibe voor HKH (v2)

Alleen `hkh` kan `mistral/glm-5-3/SUBSCRIPTION` gebruiken voor
`APPLICATION_WORK` met `STRUCTURED_GENERATION`. Deze beperking wordt zowel bij jobaanmaak
als in de catalogus en de worker afgedwongen, ook wanneer een andere tenant MISTRAL
in zijn providerconfiguratie zou opnemen. V1, API-fallback en repositorywerk zijn uitgesloten.

Het execution-image start een geïsoleerde Vibe 3.0.2-sessie met een expliciete output-cap.
De `post_agent`-hook parseert de finale tekst en valideert het volledige resultSchema.
Bij afkeuring ontvangt dezelfde sessie de concrete fout en de afgekeurde tekst voor herstel.
Na maximaal drie hook-herstelbeurten valideert de adapter onafhankelijk opnieuw; exit 0
van Vibe is onvoldoende. Ongeldige JSON/schema-uitvoer wordt niet als resultaatbestand
gepubliceerd. De bestaande serverpolicy bepaalt eventuele volgende technische attempts.

Herkenbare providerlimieten leveren een `PROVIDER_LIMIT_OBSERVED`-event op. De attempt
faalt bij een bevestigde week-/maandgrens met `PROVIDER_QUOTA_EXCEEDED`, anders met
`PROVIDER_RATE_LIMIT`. Een onduidelijke periode blijft `UNKNOWN`. Authenticatie- en overige
beschikbaarheidsfouten blijven `PROVIDER_UNAVAILABLE`; er is geen fallback naar API-betaling
of een ander model. De adapter schakelt interne Vibe-netwerkretries uit; de runtime registreert
de eerste fout en bepaalt de technische retry. JSON-herstel via de hook blijft werken.

De Vibe-journalfout `completion_failed` met `details.httpStatus` wordt tijdens uitvoering
gelezen; een gesanitiseerde exportfout is achtervang. Headers of quota-informatie die Vibe
niet bewaart, kan de runtime niet reconstrueren. Een 401 wordt niet zonder bewijs als
maandquotum geïnterpreteerd.

Deadline/terminatie wordt `EXECUTION_TIMEOUT`. Vibe-uitkomsten `token_limit`, `turn_limit`,
`price_limit` en `length` worden afzonderlijk `SESSION_TOKEN_LIMIT`, `SESSION_TURN_LIMIT`,
`SESSION_PRICE_LIMIT` en `MODEL_OUTPUT_LIMIT`. Exitcode 3 alleen bewijst geen timeout.
Onbekende procesfouten worden `ENGINE_FAILED`.

Zie [Providerlimieten en capaciteit](providerlimieten-en-capaciteit.md) voor events,
retrygedrag, verbruik bij mislukte jobs en providergebonden workercapaciteit.

## Ollama (v2)

`APPLICATION_WORK` / `STRUCTURED_GENERATION` kan via `execution: {vendorId: ollama,
model: "qwen3.5:35b", mode: API}` op een worker met Ollama draaien. De worker gebruikt
Codex met een expliciet Ollama Responses-endpoint en zonder cloudcredentials of
webzoekfunctie. Inputbestanden, schemaherstel, artifacts en deadlines volgen dezelfde
workerketen als andere CLI-providers. `LOCAL` blijft de native transcriptie-uitvoering.
De server-side API-executor claimt deze jobs niet; de geregistreerde Ollama-worker doet dat.
Zie [workerconfiguratie](../README.md#ollama-via-codex-cli).

### Mistral: concept, formaatherstel en diagnostiek

De Mistral-adapter bewaart het expliciete finale antwoord uit de `post_agent`-hook. Als het
antwoord het JSON-schema niet haalt, voert hij maximaal drie afzonderlijke herstelruns uit
met hetzelfde model, zonder tools of de oorspronkelijke bronbestanden. Herstel krijgt maximaal
60 seconden per run binnen de oorspronkelijke jobdeadline. Geldige velden worden bij eenvoudige
schema's behouden; ieder hersteld document wordt opnieuw volledig gevalideerd.

Dit blijft één technische attempt: extra modelaanroepen zijn zichtbaar via `mistral.phase` en
worden samen met het onderzoek in de usage geteld. Een uitvoeringsfout wordt niet als een
JSON-fout hersteld. `mistral.diagnostic` bewaart bekende exit-/providerstatussen en een vaste
foutcategorie. Er wordt geen ruwe stderr, reasoning, providerconfiguratie of fouttekst gelogd.
Zonder voldoende bewijs blijft de fout `ENGINE_FAILED`; context- en verbindingsfouten kunnen
specifieker worden geclassificeerd. De afwezigheid van een limietevent bewijst geen vrij quotum.

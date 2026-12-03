# ChatGPT → Agent Runtime via OAuth-MCP

Deze tweede koppeling staat los van de MCP-server van Robberts assistent. Robberts assistent
beheert banklezen, notities en assistentgesprekken. Agent Runtime start Codex/Claude op de
bestaande altijd draaiende worker. Desktop Commander is hiervoor niet nodig. Er zit geen extra
AI-model voor routering tussen ChatGPT en de gekozen Codex/Claude-opdracht.

Status 3 december 2026: PR #9 is gemerged, alle 127 Maven-tests slagen, de productie-CI
is groen en image `sha-cbdfb9b` is gepubliceerd. De nieuwe worker-JAR is op macbook-server
geïnstalleerd en online bevestigd. De echte ChatGPT-callback voor deze resource is
`https://chatgpt.com/connector/oauth/Qcfu4LGBNGKp`; het clientgeheim blijft onveranderd.
De productie-uitrol is gezond bevestigd: resource-/autorisatiemetadata geven 200 en een
anonieme MCP-aanroep geeft 401 met de juiste resourcechallenge. De actieve pod gebruikt de
echte callback. Robbert heeft de ChatGPT-app **Robberts Agent Runtime** verbonden met
`agents:read`, `agents:run` en `agents:cancel`. Plugin-id:
`plugin_asdk_app_6b10fe3d9d748191a1784c62616edd55`.
De configrevisie op de podtemplate zorgt dat callback-/secretwijzigingen ook een rollout starten.

## Bevestigde verbindingstest

Op 3 december 2026 startte ChatGPT via de echte OAuth-MCP-koppeling één Codex-opdracht,
na `agents_catalog`. Request-id `mcp-smoke-20261203-01`, Runtime-job
`4e62695d-81bb-486c-8b52-9eeede579db7`, model `gpt-6-sol`, modus `SUBSCRIPTION`.
`agents_status` gaf `SUCCEEDED` / `COMPLETED` met het exacte resultaat
`{"summary":"MCP_CODEX_OK_20261203"}`. De management-API bevestigde dezelfde job en uitkomst.
Er was geen repository of inputbestand meegegeven. De test gebruikte geen persoonlijke data.

Ook Claude is via hetzelfde ChatGPT-gesprek daadwerkelijk gestart en voltooid:
request-id `mcp-smoke-20261203-claude-01`, Runtime-job
`98bae19d-064d-4247-a203-89ad22d4d399`, model `claude-sonnet-5-5`, modus `SUBSCRIPTION`.
Uitkomst `SUCCEEDED` / `COMPLETED`, exact `{"summary":"MCP_CLAUDE_OK_20261203"}`;
onafhankelijk bevestigd via de management-API. Voor beide tests is `agents_start` eenmaal
aangeroepen. Dit bevestigt starten, uitvoeren en resultaat terughalen; er is geen live
codewijziging, Git-publicatie, annulering of Pixel-spraaktest met deze tweede koppeling gedaan.

## Functies en grenzen

- `agents_catalog`: beschikbare abonnementsmodellen en toegestane repositoryaliassen.
- `agents_list` en `agents_status`: eigen MCP-opdrachten en status van codeopdrachten van
  Software Factory binnen toegestane repositories. Resultaten uitsluitend van eigen MCP-jobs.
  Geen prompts, transcripten, foutteksten of resultaten van andere consumenten.
- `agents_start`: aparte Codex/Claude-opdracht met een JSON-samenvatting als resultaat.
- `agents_start_repository`: codewerk in een geregistreerde repository op een eigen
  `mcp/<24 hex>`-branch, vanaf `main` of de opgegeven bestaande basisbranch. Worker maakt
  alleen een ontbrekende branch aan met een lege Git-lease; bestaande branches worden nooit
  teruggezet. Publicatie van code volgt pas na `.factory/verification.yaml`-controles.
- `agents_cancel`: uitsluitend eigen MCP-opdrachten stoppen.

Dit zijn Runtime-sessies, geen toegang tot willekeurige bestaande Codex/Claude Desktop-chats.
Er is geen vrije terminal, SQL-proxy, productie-inlogcredential, GitHub-token of clustercredential
voor ChatGPT. Geen automatische merge/deployment of nieuwe GitHub-repositoryprovisioning.
Werk vindt plaats in bestaande geïsoleerde workercheckouts; dit verandert geen normale lokale
Codex/Claude-startdirectory. Alleen geregistreerde repositoryaliassen zijn bereikbaar.

Elke start vraagt een stabiele `requestId`. Een retry met dezelfde identifier en inhoud levert
hetzelfde job-id op; gewijzigde inhoud wordt geweigerd. Gebruik bij verbindingsverlies dezelfde
argumenten; maak geen nieuwe identifier zonder de vorige opdracht te controleren.

## Beveiliging

Eigen resource `https://agent-runtime.vdzonsoftware.nl/mcp`, OAuth-client `agent-runtime-chatgpt`,
PKCE S256, exacte ChatGPT-callback, Google-login met nonce en CSRF, eigenaar binnen bestaande
Runtime-adminallowlist. Scopes `agents:read`, `agents:run`, `agents:cancel` worden apart toegestaan.
Opaque toegangstokens gelden 10 minuten; refresh wordt geroteerd, maximaal 7 dagen per grant.

OAuth-staat staat met AES-256-GCM in PostgreSQL (Flyway V14); tokenindexen bevatten alleen SHA-256.
Transacties en revisies voorkomen gelijktijdige refresh/code-consumptie en verloren wijzigingen.
Een bestaande managementsessie kan grants bekijken/intrekken via
`GET /v2/management/mcp/connections` en `DELETE /v2/management/mcp/connections/{id}`.
Een MCP-token of consumenttoken geeft geen managementtoegang. Disconnect in ChatGPT is ook
mogelijk; bij twijfel trek server-side de volledige grant in. Reeds gestarte opdrachten lopen
onafhankelijk van de OAuth-grant door; annuleren is een aparte expliciete actie.

MCP gebruikt de vaste interne tenant `chatgpt-mcp`, zonder publiek consumenttoken. Jobs krijgen
geen `environmentKeys`. `AR_MCP_REPOSITORY_ALIASES` begrenst repositorytoegang; standaard leeg.
Software Factory en andere consumenten behouden hun bestaande beleid.

## Installatie

1. Test met Java 21: `mvn -B --no-transfer-progress verify`.
2. Installeer de nieuwe worker-JAR op macbook-server wanneer er geen actieve jobs zijn.
   De bestaande LaunchAgent start na opnieuw inloggen en bewaakt de worker; immutable JARs
   voorkomen dat een nieuwe build een draaiende worker beschadigt.
3. Publiceer server met MCP nog uitgeschakeld. Acceptatie forceert `AR_MCP_ENABLED=false`.
4. Maak in ChatGPT een aparte app voor de runtime-URL en neem de getoonde callback exact over.
5. `uv run tools/setup-mcp-secret.py --owner robbertvdzon@gmail.com --callback <callback>
   --codex-model <worker-model> --claude-model <worker-model>` maakt alleen lokale configuratie
   en een afzonderlijke productie-SealedSecret. `.keys/` blijft gitignored, credentials mode 0600.
6. Voeg de SealedSecret toe aan `deploy/production/kustomization.yaml` en publiceer via GitOps.
   Secret wordt niet naar acceptatie of previews gekopieerd. Kopieer het clientgeheim één keer
   rechtstreeks vanuit het private bestand naar ChatGPT; nooit in chats/logs/documentatie.
7. Koppel als eigenaar, kies scopes, test eerst catalogus/status en daarna een expliciete kleine
   AI-opdracht zonder repositorywijzigingen. Verifieer echte afronding op de worker.

Bewaar geen credentials in AGENTS.md of infrastructuurdocumentatie. Beschrijf daar uitsluitend
welke service verantwoordelijk is, de openbare toolnamen en de veilige grenzen. MCP-instructies
noemen Robberts assistent voor persoonlijke gegevens; daarvoor hoeft een model geen hele
infrastructuurrepository te lezen.

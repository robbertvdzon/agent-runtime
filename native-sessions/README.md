# Native Codex en Claude op de Mac-server

Dit is een zelfstandige REST-adapter naast de bestaande Agent Runtime-jobdienst. Een
opdracht wordt een persistente native Codex-/Claude Code-sessie, zonder Dockerjob en
zonder extra routeringsmodel. Alleen de backend van Robberts assistent krijgt een
clientcertificaat. ChatGPT gebruikt uitsluitend de OAuth-MCP van die assistent.

## Mogelijkheden en grenzen

| Functie | Codex | Claude |
|---|---|---|
| Bestaande lokale gesprekken lezen | Officiële gedeelde App Server-daemon | Officiële Agent SDK, lokale Code-/SDK-historie |
| Nieuwe gesprekken | `thread/start` + `turn/start` | Persistente `ClaudeSDKClient` |
| Eigen gesprek vervolgen | Ja, ook na adapterherstart | Ja, met SDK-resume na adapterherstart |
| Actieve beurt bijsturen | `turn/steer` met actuele `expectedTurnId` | Niet geverifieerd; SDK-vervolgbericht of expliciet onderbreken |
| Elders beheerde gesprekken schrijven | Bewust geblokkeerd | Bewust geblokkeerd: geen tweede schrijver |
| UI | Desktopapp moet met dezelfde host/daemon verbonden zijn | Idle overdracht via `claude --desktop --resume`; daarna geen API-schrijfrecht |

Algemene claude.ai-webchats zijn geen Claude Code-historie. Een lokaal sessiebestand
of geslaagde API-aanroep bewijst geen zichtbaarheid in een desktopapp. Die UI-controle
blijft een afzonderlijke verificatie. API-ontvangst bewijst evenmin een geslaagde modelbeurt,
groene build of deployment. Codex-persistsnapshots kunnen tijdelijk achterlopen: lees
`runtimeStatus`, `observedStatus` en `persistedStatus` samen. Bij Claude betekent
`NOT_LOADED` uitsluitend niet geladen in deze adapter; externe activiteit is dan onbekend.

## Beveiliging

- Alleen HTTPS met wederzijdse TLS en exacte client-CN `robberts-assistent`; geen publieke
  tunnel, browser-CORS, gedeeld shelltoken of wachtwoordendpoint.
- Vaste gitroot en projectnamen; geen modelgestuurde URL, shellendpoint of pad buiten de gitroot.
- De service start vanuit `~/git`. Codex gebruikt die cwd met uitsluitend het doelproject
  als writable workspace. Het gewone Codex-workspaceprofiel staat bredere leesacties toe;
  dit is geen harde read-only gitrootgrens. Geef deze hostaccount geen productie-debuglogins.
- Claude gebruikt de doelprojectmap als cwd voor de vendor-sandbox, met de hele gitroot
  als leescontext. OS-sandbox vereist, geen unsandboxed fallback; hooks weigeren gevoelige
  bestandspaden en schrijven in andere projecten. Deze beperkingen zijn geen complete
  bescherming tegen kwaadaardige code met toegang tot hetzelfde OS-account.
- Persoonlijke Claude-MCP-configs worden niet ingeladen. De service geeft alleen een kleine
  omgevingsallowlist door, geen Runtime-job- of productie-appcredentials. Gewone providerlogin
  blijft lokaal. Een codeagent krijgt nooit de assistentclientkey in zijn omgeving.
- Alle mutaties vereisen `requestId`; SQLite claimt vóór uitvoering. Zelfde opdracht-id geeft
  hetzelfde antwoord; gewijzigde argumenten worden geweigerd. Onzekere uitvoer wordt niet
  stilzwijgend opnieuw uitgevoerd. Begin dan niet met een nieuwe id: lees eerst de toestand.
- Handmatig een API-beheerde Claude-chat elders hervatten is niet betrouwbaar te detecteren.
  Gebruik eerst de expliciete idle UI-overdracht; start niet tegelijk een eigen CLI/UI-schrijver.
- Alleen gebruikers-/assistenttekst naar de assistent, geen verborgen redenering of ruwe
  tooluitvoer. Secretfiltering is best effort; bewaar geen secrets in codeagentgesprekken.
- Goedkeuringen zijn afzonderlijke acties. Toon de concrete vraag en vraag menselijke
  toestemming; een algemene codeopdracht is geen goedkeuring voor provideruitzonderingen.
- Config, sleutels, SQLite en logs zijn owner-only. CA-private key blijft uitsluitend op
  de beheerlaptop, client-private key alleen bij beheerder en assistentbackend. De Mac-server
  ontvangt uitsluitend serverkey/-certificaat en publieke client-CA.

## Installatie

Python >=3.10, officiële Claude CLI met gewone login en officiële Codex-daemon met gewone
login. Installeer bewust een ondersteunde daemonversie; de globale Runtime-worker en CLI
worden door deze installer niet vervangen. Afhankelijkheden staan gepind in `requirements.txt`.

Maak op de beheerlaptop een nieuwe private certmap:

```sh
python3 generate_tls.py --output /private/beheer/native-tls --server-ip 192.168.178.152 --server-name macbook-server
```

Kopieer uitsluitend `server.key`, `server.pem`, `ca.pem` naar de server. Zet de client-PKCS12,
het wachtwoord en publieke CA via Sealed Secrets in de assistentbackend. Print geen keys of
wachtwoorden. Leafcertificaten verlopen na één jaar; roteer beide kanten vóór afloop.

Maak op de Mac-server een regulier bestand met mode 0600, bijvoorbeeld
`~/.local/share/robberts-native/config.json`, met deze structuur:

```json
{
  "hostId": "macbook-server",
  "gitRoot": "/Users/robbert/git",
  "listenAddress": "192.168.178.152",
  "port": 7443,
  "clientName": "robberts-assistent",
  "stateFile": "/Users/robbert/.local/share/robberts-native/state.sqlite",
  "statusFile": "/Users/robbert/.local/share/robberts-native/status.json",
  "serverCertificate": "/Users/robbert/.local/share/robberts-native/tls/server.pem",
  "serverKey": "/Users/robbert/.local/share/robberts-native/tls/server.key",
  "clientCa": "/Users/robbert/.local/share/robberts-native/tls/ca.pem",
  "codexSocket": "/Users/robbert/.codex/app-server-control/app-server-control.sock",
  "codexCli": "/Users/robbert/.local/share/robberts-native/codex/0.174.0/bin/codex",
  "claudeCli": "/opt/homebrew/bin/claude"
}
```

```sh
python3 install_macos.py --config ~/.local/share/robberts-native/config.json
```

De installer maakt een inhoudsgehashte release en LaunchAgent
`nl.vdzon.agent-factory.native`, met RunAtLoad/KeepAlive. Start automatisch **na aanmelden**;
FileVault-ontgrendeling en een gebruikerssessie blijven vereist. Geen onbewezen claim dat
hij vóór aanmelden of zonder ontgrendeling start. Een upgrade vereist `--replace-idle` en een
actuele status zonder actieve of onbekende sessies. Een echte reboot is afzonderlijk te testen.

## REST-contract en verificatie

Routes staan in `openapi.json`; strikte write-schema's in `native_api.SCHEMAS`.
Alle antwoorden zijn `no-store`, maximaal 2 MB; JSON-requests maximaal 64 KiB.
Fouten bevatten geen credentials of ruwe provider-/appantwoorden. Gebruik bij 409/503 eerst
sessiestatus en bestaande idempotentiesleutel; geen automatische nieuwe opdracht.

```sh
python3 -m venv /tmp/native-test-env
/tmp/native-test-env/bin/pip install -r requirements.txt
/tmp/native-test-env/bin/python -m unittest discover -s .
```

Tests bewijzen mTLS-afwijzing zonder certificaat/verkeerde identiteit, strikte schema's,
parallelle en herstartbestendige idempotentie, onzekere uitkomsten, schrijverschap,
padgrenzen, secretpaden, echte Codex-berichttypes en live versus persistente status.
Providerlogin en UI zijn aanvullende live-tests, geen onderdeel van de netwerklokale tests.

Op 5 december 2026 zijn op macbook-server beide providers gestart en vervolgd via hun
native API; de mTLS REST-route heeft van beide een verwacht synthetisch antwoord ontvangen.
Dezelfde REST-start tweemaal leverde hetzelfde sessie-id op. UI-zichtbaarheid en echte reboot
waren bij deze documentatiestand nog niet bevestigd.

## Enige publieke MCP-ingang

De productie-MCP in Agent Runtime is expliciet uitgezet via `AR_MCP_ENABLED=false`.
ChatGPT gebruikt de OAuth-MCP van Robberts assistent; die roept deze native service via
wederzijdse TLS aan. Op 5 december zijn via de echte ChatGPT-connector een Codex- en een
Claude-sessie gestart en teruggelezen. De gewone Runtime-v2-jobdienst en haar consumenten
blijven bestaan, onder andere voor domein-AI in bestaande applicaties.

# Abonnementsgebruik meten

Agent Runtime bewaart de percentages die een provider zelf voor een abonnement meldt. Het doel is
om op basis van echte metingen te beoordelen of een goedkoper abonnement volstaat. De monitor toont
ze onder **Gebruik & kosten → Abonnementsgebruik**; zie [Beheerinterface](beheerinterface.md).

Percentages gelden voor het **hele account**, inclusief interactief gebruik buiten Agent Runtime.
Ze worden nooit uit tokens of bedragen afgeleid. Een ontbrekende meting blijft onbekend.

## Wat is per provider meetbaar?

| Provider | Bron | Zonder job | Meetbaar | Beperking |
|---|---|---|---|---|
| Claude | `rate_limit_event` tijdens iedere gewone run | nee | 5 uur, week, modelspecifieke week en resets | het veld `unifiedWindows` is niet publiek gedocumenteerd; het abonnement wordt niet gemeld |
| Claude | lokaal commando `/usage` (`usage_report`) | ja | idem | vereist een eigen claude.ai-login met scope `user:profile`; `setup-token` is onvoldoende |
| Codex | app-server `account/rateLimits/read` | ja | alle gemelde vensters, resets en abonnementstype | ChatGPT Pro meldt momenteel geen vijfuursvenster |
| Mistral Vibe | geen | – | niets | de provider stelt geen abonnementspercentage beschikbaar |
| Ollama, whisper | geen | – | n.v.t. | lokaal, geen abonnement |
| OpenAI-API, ElevenLabs | geen | – | n.v.t. | alleen kosten, zie [Verbruiksregistratie](verbruiksregistratie.md) |

Geen van deze bronnen start een modelaanroep. Metingen kosten geen tokens of geld.

## Frequentie en betrouwbaarheid

- Tijdens Claude-runs stuurt Claude Code een melding wanneer een limiet verandert.
- Daarnaast vraagt de worker iedere vijf minuten (`AR_SUBSCRIPTION_USAGE_INTERVAL_SECONDS=300`,
  `0` schakelt dit uit) de limieten op van Codex en, met een eigen login, van Claude. Dit gebeurt in
  een kortlevende execution-container van maximaal 45 seconden.
- Jobthreads plaatsen metingen alleen in een begrensde wachtrij. Verzenden en opvragen gebeurt op
  achtergrondthreads. Een mislukte meting beïnvloedt geen job en wordt pas opnieuw gelogd als de
  reden verandert; provideruitvoer komt niet in die log.
- De server bewaart per account, limiet en minuut één rij met de hoogste waarde. Herhaling en
  gelijktijdige workers geven dus geen dubbele metingen en percentages worden nooit opgeteld.
- Een reset is zichtbaar aan een latere resettijd. Is er na een reset nog niet gemeten, dan is de
  huidige stand onbekend en niet nul.
- Metingen blijven 400 dagen bewaard (`AR_SUBSCRIPTION_USAGE_RETENTION_DAYS`).

## Aanmelding en geheimen

De server ontvangt geen credentials. Codex-accounts krijgen een onomkeerbaar pseudoniem. Claude
meldt geen account; `AR_CLAUDE_ACCOUNT_ALIAS` (standaard `default`) benoemt het. Gebruik op workers
met hetzelfde Claude-abonnement dezelfde alias en bij verschillende abonnementen verschillende.

Codex gebruikt standaard een tijdelijke kopie van `AR_CODEX_CREDENTIALS_DIR`. Een kopie mag de login
niet vernieuwen, want dat kan de oorspronkelijke ongeldig maken. Verloopt de login binnen vijftien
minuten of is hij bijna acht dagen niet vernieuwd, dan slaat de worker de meting over tot de login
op de worker is ververst.

Een eigen meetlogin voorkomt dat en is voor Claude nodig om ook zonder runs te meten. De map hoort
uitsluitend bij deze meting, staat op één worker en wordt beschrijfbaar gemount:

```bash
install -d -m 700 /absolute/path/claude-usage-login
docker run --rm -it -v /absolute/path/claude-usage-login:/usage-login -e CLAUDE_CONFIG_DIR=/usage-login --entrypoint claude ghcr.io/robbertvdzon/agent-runtime-execution:main auth login
```

Zet daarna `AR_CLAUDE_USAGE_LOGIN_DIR=/absolute/path/claude-usage-login`. Voor Codex werkt hetzelfde
met `CODEX_HOME=/usage-login`, `--entrypoint codex`, `login --device-auth` en
`AR_CODEX_USAGE_LOGIN_DIR`. Deze mappen komen nooit in een jobcontainer.

## Abonnement en simulatie

Codex meldt het abonnementstype; voor Claude staat het op de server in `AR_CLAUDE_PLAN_TYPE`
(standaard `max_5x`). Pas dit aan wanneer het abonnement verandert, zodat de historie gescheiden
blijft. De simulatie vermenigvuldigt gemeten percentages met een conversiefactor:

- Claude Max 5x → Pro: `AR_CLAUDE_DOWNGRADE_FACTOR=5`, door Anthropic vermeld voor beide vensters;
- ChatGPT Pro → Plus: `AR_CODEX_DOWNGRADE_FACTOR=5`, een **aanname** op basis van de prijs. OpenAI
  publiceert geen verhouding. Het vijfuursvenster van Plus is op Pro niet meetbaar.

Een venster telt als onvoldoende wanneer de hoogste meting maal de factor minstens 100% is. Het
oordeel gebruikt de laatste negentig dagen op het huidige abonnement:

| Oordeel | Voorwaarde |
|---|---|
| lijkt niet haalbaar | een weekvenster, of meer dan 5% van de gebruikte vijfuursvensters, komt boven de grens |
| nog te weinig metingen | minder dan veertien dagen gemeten |
| krap | een vijfuursvenster boven de grens, of een geschatte piek vanaf 80% |
| lijkt haalbaar | overige gevallen |

De uitkomst is een schatting. Pieken tussen metingen ontbreken, een goedkoper abonnement kan andere
modellen bevatten en het gedrag bij een bereikte limiet is niet gesimuleerd.

## Uitrol

Werk eerst de server bij (migratie V15 loopt automatisch) en daarna de worker-JAR's. Een oudere
worker blijft werken, maar meet niets. Een nieuwe worker tegen een oudere server laat metingen vallen.
Een vertraagde container of onbereikbare server geeft alleen een gat in de grafiek.

De routes zijn `POST /v2/workers/{workerId}/subscription-usage` (worker) en
`GET /v2/management/usage/subscriptions?hours=24|168|720|2160` (beheerder).

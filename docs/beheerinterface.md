# Beheerinterface

De Agent Runtime-server levert een responsive Flutter Web-monitor op `/`. De interface gebruikt
uitsluitend de beveiligde management-API en heeft geen rechtstreekse databasetoegang.

## Inloggen

Productie gebruikt Google Identity Services. De browser haalt de publieke OAuth-configuratie op,
verkrijgt een Google ID-token en wisselt dat via `POST /v1/auth/google` in voor een tijdelijk
Runtime-sessietoken. De server laat alleen geverifieerde Google-accounts uit `AR_ADMIN_EMAILS` toe.

De dialoog bevat daarnaast een ingeklapte **Inloggen met een beheertoken**-route. Deze noodroute
gebruikt `AR_ADMIN_TOKEN`. Een verlopen of ongeldig sessietoken opent de login opnieuw.

## Navigatie

De monitor heeft vier operationele lijsten, een gebruiksoverzicht en een jobdetail:

- **Actieve jobs**;
- **Wachtrij**;
- **Afgeronde jobs**;
- **Workers**;
- **Gebruik & kosten**;
- **Jobdetail**, bereikbaar door een jobkaart te openen.

Op desktop staat de navigatie links. Onder 760 pixels gebruikt de interface een onderste
navigatiebalk. De header toont de serveromgeving, een verversactie, de loginactie en bij een fout
de laatste succesvolle momentopname.

## Joblijsten

Iedere jobkaart toont:

- technische naam en status;
- applicatie, jobsoort, provider, model en de expliciete uitvoeringswijze **API (werkelijk)**,
  **SUBSCRIPTION (abonnement)** of **MOCK**;
- fase, wachtreden of voortgang wanneer aanwezig;
- de eerste 240 tekens van de prompt;
- de eerste 240 tekens van het resultaat wanneer aanwezig;
- het aantal meegegeven inputattachments;
- het aantal teruggekomen outputartifacts;
- de lokale aanmaak- en afrondtijd, de looptijd vanaf de eerste workerattempt en de kostenstatus.

Historische v1-jobs hebben doorgaans geen betrouwbare kostenregistratie. De monitor toont daarvoor
expliciet **Niet beschikbaar (v1)** en behandelt dit niet als een bedrag van nul.

De actieve lijst bevat uitsluitend `RUNNING`. De wachtrij bevat `QUEUED` en
`WAITING_FOR_WORKER`, gesorteerd op serverprioriteit en aanmaaktijd. De server levert als reden
`klaar om te claimen`, `wacht op geschikte worker` of `uitgesteld tot retrymoment`.

Actieve jobs en de wachtrij verversen iedere vijf seconden. De verversknop haalt iedere lijst
direct opnieuw op. Een mislukte refresh laat de vorige momentopname staan en toont een
verbindingsindicator.

## Afgeronde jobs

De afgeronde lijst bevat `SUCCEEDED`, `FAILED` en `CANCELLED`, nieuwste eerst. De server levert
maximaal dertig regels per pagina. **Vorige** en **Volgende** gebruiken een opaak cursorveld.

Filteren gebeurt server-side op consumer, aanmaaktijd en titel (technische naam of job-ID). De
bestaande parameter `search` blijft compatibel en zoekt ook op applicatie. Filters en cursor staan
in de browser-URL, zodat een refresh dezelfde selectie opent. `from` is inclusief en `until`
exclusief; beide gebruiken een ISO-8601-tijdstip.

## Gebruik & kosten

### Abonnementsgebruik

Bovenaan staan per provideraccount de werkelijk gemelde percentages: verbruikt, resterend en de
tijd tot de reset. Een balk is groen onder 70%, oranje vanaf 70% en rood vanaf 90%; vanaf 70% staat
er ook tekst bij. **Onbekend** betekent dat er geen actuele meting is, niet dat het verbruik nul is.
De grafiek toont 24 uur of 7, 30 of 90 dagen. Lijnen zijn afzonderlijk uit te zetten, een
stippellijn markeert een reset en een onderbreking betekent dat er niet is gemeten. Aanwijzen,
aantikken of Vorige/Volgende meting toont het exacte percentage en tijdstip. Lange periodes zijn
uitgedund met de hoogste echte meting per interval.

**Simuleer** schat of een goedkoper abonnement volstaat. Metingen, conversiefactoren en
beperkingen staan in [Abonnementsgebruik meten](abonnementsgebruik.md). Deze sectie heeft een eigen
periode en staat los van de bedragen hieronder.

### Verbruikswaarde en API-kosten

Het kostenoverzicht toont alle geconfigureerde en historisch aangetroffen v2-projecten, ook
zonder gebruik. Eén periodekeuze geldt voor totalen, projectranglijst, tijdlijn en modeldetails.
Snelle keuzes zijn de laatste 7, 30 of 90 dagen, deze maand en vorige maand. Een eigen periode
kan 1 tot en met 366 kalenderdagen omvatten; de einddatum is inclusief. De daggrenzen volgen
**Europe/Amsterdam**, inclusief zomer- en wintertijd.

De bronkeuze **Alles / API / Abonnement** en de projectselectie werken op dezelfde momentopname.
Projecten staan standaard op hoogste bekende verbruikswaarde; sorteren op runs of naam is ook
mogelijk. Klik op een project voor zijn tijdlijn, model-/provider-/bronuitsplitsing en runs.
Teruggaan behoudt periode en bronfilter. De tijdlijn toont dagen of maandag-gebaseerde weken;
een gedeeltelijke week bevat alleen de geselecteerde dagen. Aanwijzen, aantikken of de knoppen
Vorige/Volgende periode tonen exacte bedragen. Kleine bedragen worden als bijvoorbeeld
**< US$ 0,01** weergegeven; details bewaren zes decimalen.

Een run is een technische **uitvoering (attempt)**, inclusief retries en mislukte uitvoeringen.
Bedragen en metingen worden toegeschreven aan de startdatum van die uitvoering. Verversen kan
het bedrag van een nog draaiende uitvoering aanvullen. Lokale uitvoeringen, mocks, v1-jobs en
jobs die nog niet gestart zijn vallen buiten dit kostenoverzicht. De tabel **Gebruik per provider
en model** telt lokale uitvoeringen wel mee. Zij toont per project het aantal runs en het aandeel,
met onderscheid tussen abonnement, API en lokaal, en volgt de gekozen periode, bron en het project.

De drie totalen onderscheiden:

- **Totale verbruikswaarde**: bekende API-kosten plus geschatte abonnementswaarde;
- **API-kosten**: providergerapporteerde (`DIRECT`) of berekende (`CALCULATED`) kosten;
- **Abonnementswaarde**: het hypothetische API-equivalent (`API_EQUIVALENT`).

Het API-equivalent is geen werkelijk betaald bedrag, geen extra factuur en geen indicator van
resterende abonnementsruimte. Vaste abonnementen en toegerekende abonnementskosten (`ALLOCATED`)
worden niet bij deze verbruikswaarde opgeteld. Een directe providerprijs vervangt de berekende
prijs voor dezelfde meting en valuta; een directe prijs zonder meting vervangt de berekeningen
voor die uitvoering en valuta. Bedragen in verschillende valuta worden nooit opgeteld; wanneer
meerdere valuta voorkomen verschijnt een valutakeuze voor bedragen, ranglijst en grafiek.
Runaantallen blijven aantallen voor de gekozen bron en periode, onafhankelijk van de valuta.

Uitvoeringen zonder kostenregistratie krijgen **Onbekend**, niet nul. Bij deels ontbrekende
metingen of tarieven vermeldt de pagina aantallen ongeprijsde en gedeeltelijk gemeten runs.
De ranglijst en gemiddelden gebruiken de bekende bedragen. Een lege periode toont nul gebruik.
Bij een mislukte refresh blijft de vorige momentopname zichtbaar met een melding; na een nieuwe
periodekeuze worden oude bedragen verborgen totdat de passende gegevens beschikbaar zijn.

De dashboard-API leest één consistente, alleen-lezen momentopname. Kosten en metrics worden
apart opgehaald om vermenigvuldiging door joins te voorkomen. Bestaande consumers- en
usage-summaryroutes blijven beschikbaar voor compatibiliteit.

## Workers

De workerlijst toont per geregistreerde worker:

- worker-ID;
- `ONLINE`, `STALE` of `OFFLINE`;
- actieve en maximale capaciteit;
- providers en capabilities;
- de technische naam van de actuele job of **Beschikbaar**.

De managementrespons bevat geen credentialwaarden, lokale paden, fencing tokens of
providercredentials.

## Jobdetail

Jobdetail laadt `GET /v2/management/jobs/{jobId}` en opent standaard **Gesprek**. De opdracht staat
bovenaan, gevolgd door selecteerbare agentberichten met Markdown-opmaak. Claude-streamfragmenten
en Codex-events worden naar hetzelfde gespreksmodel vertaald. Een volledig bericht vervangt de
bijbehorende gestreamde tekst; het verschijnt niet nogmaals als een losse kaart.
Lange opdrachten beginnen ingeklapt en blijven volledig beschikbaar via **Volledige opdracht tonen**.

Toolaanroepen staan als compacte, inklapbare stappen tussen de berichten. Uitklappen toont invoer
en uitvoer. De status **Bezig**, **Afgerond** of **Mislukt** blijft ook dichtgeklapt zichtbaar. Bij een
afgeronde job wordt een tool zonder ontvangen eindstatus als **Niet afgerond** getoond. Fouten
blijven zichtbaar zonder eerst de volledige uitvoer te openen. Het gevalideerde eindresultaat wordt
met zijn eigen velden leesbaar weergegeven; de monitor verzint geen samenvatting.

**Technische details** bevat de jobmetadata, attempts, het oorspronkelijke resultaat en de ruwe
events. Opstartmeldingen, onbekende events en historische JSON-regels die al vóór opslag waren
afgekapt, blijven daar beschikbaar. Interne providerredenering wordt niet als agentbericht
weergegeven; expliciet aangeleverde openbare voortgangssamenvattingen wel. Inputattachments,
outputartifacts, verificatieresultaten en veilige foutmeldingen blijven op de detailpagina aanwezig.

De detailpagina ververst iedere drie seconden, met alleen transcriptdelen na het laatste
sequence-nummer. Alle beschikbare pagina's worden direct opgehaald, ook als een pagina uitsluitend
technische jobevents bevat. De cursor blijft behouden na een lege poll en herhaalde delen worden
per attempt en `partId` ontdubbeld. Overlappende polls worden voorkomen. Bij afronding worden ook
de eindstatus en het resultaat vernieuwd.

Tijdens live volgen blijft de weergave bij de nieuwste tekst. Terugscrollen pauzeert dat volgen;
**Nieuwe activiteit** brengt de lezer weer naar het einde. Uitgeklapte stappen blijven open bij
updates. Bij een verbindingsfout blijft de eerder geladen inhoud zichtbaar.

Nieuwe workeruitvoer wordt vóór opslag geredigeerd en in delen van maximaal 8192 tekens verzonden.
De management-API geeft `streamId` en `final` door, zodat de monitor een lange providerregel eerst
volledig kan samenvoegen en daarna interpreteren. `hasMore` geeft aan of de volgende eventpagina
moet worden opgehaald. Deze velden zijn aanvullend; bestaande opgeslagen transcripten zonder
streammetadata blijven ondersteund.

## Attachments en artifacts

De detailrespons bevat voor inputattachments alleen ID, bestandsnaam, MIME-type, grootte, SHA-256
en aanmaaktijd. De UI haalt de bytes met beheerauthenticatie op via:

```text
GET /v2/management/jobs/{jobId}/attachments/{attachmentId}
```

Een geslaagd resultaat bevat dezelfde metadata voor artifacts. De UI gebruikt hiervoor de
tenant-/adminroute:

```text
GET /v2/management/jobs/{jobId}/artifacts/{artifactId}
```

PNG-, JPEG- en WebP-bestanden worden inline als afbeelding weergegeven. Ieder bestand behoudt een
downloadknop en toont bestandsnaam, MIME-type, leesbare grootte en SHA-256. De list- en detail-API
bevatten geen Base64 of bestandbytes.

## Management-API

De Flutter-monitor gebruikt deze routes:

```text
GET  /v1/management/environment
GET  /v2/management/jobs/running
GET  /v2/management/queue
GET  /v2/management/jobs/completed?title=&consumer=&from=&until=&limit=30&cursor=
GET  /v2/management/jobs/{jobId}
GET  /v2/management/jobs/{jobId}/transcript?afterSequence=&limit=
GET  /v2/management/jobs/{jobId}/attachments/{objectId}
GET  /v2/management/jobs/{jobId}/artifacts/{objectId}
GET  /v2/management/workers
GET  /v2/management/usage/dashboard?from=2026-09-01&through=2026-09-15&timeZone=Europe/Amsterdam
GET  /v2/management/usage/subscriptions?hours=168
GET  /v2/management/consumers?from=&until=
GET  /v2/management/usage/summary?from=&until=&groupBy=TENANT,VENDOR,MODEL,MODE,TASK_TYPE
```

De overige `/v1/management`-routes zijn met de v1-API verwijderd. Alleen de login
(`/v1/auth/config`, `/v1/auth/google`) en `GET /v1/management/environment` dragen nog het oude
padvoorvoegsel, omdat de beheerinterface ze onder die naam aanroept. Alle managementroutes
gebruiken dezelfde adminidentiteit.

## Vormgeving en toegankelijkheid

De interface gebruikt een lichte groen-witte navigatie, witte kaarten, donkere tekst en zichtbare
randen. Status en bestandsaanwezigheid worden met tekst en iconen aangegeven, niet alleen met
kleur. Desktop en mobiel gebruiken dezelfde informatiehiërarchie.

Widgettests controleren login, previews, attachment-/artifactaantallen, inline
afbeeldingsvoorbeelden en een jobkaart op 320 pixels met 200% tekstvergroting. `flutter analyze`,
`flutter test` en de release-webbuild draaien in CI.

## Build en inbedding

```bash
cd monitor-ui
flutter analyze
flutter test
cd ..
bash monitor-ui/tool/build_and_sync.sh
```

De gesynchroniseerde bestanden worden onderdeel van de server-JAR en de servercontainer.

De webbuild registreert geen service-worker. Een oude Flutter-service-worker krijgt via
`flutter_service_worker.js` een `no-store` kill-switch die zijn caches wist en zichzelf
deregistreert. `index.html`, bootstrap, versiegegevens en vaste assets moeten steeds revalideren;
alleen `main.<content-hash>.js` is een jaar immutable. JSON-GET's gebruiken bovendien een unieke
cacheparameter en `/v1/**` en `/v2/**` antwoorden met `no-store, private`. Een open tab controleert
iedere dertig seconden `version.json` en herlaadt bij een afwijkende build-ID na het opruimen van
eventuele oude browsercaches.

# fints-mcp

MCP-Server für [Hibiscus](https://www.willuhn.de/products/hibiscus/): Kontobewegungen abfragen und
SEPA-Überweisungen (auch Echtzeit) ausführen – direkt auf den vorhandenen Daten unter `~/.jameica`.

## Aufbau

Ein kleines Jameica-Plugin (`hibiscus.mcp`), das in einer Jameica-**Server**-Instanz neben Hibiscus läuft
und MCP über `http://127.0.0.1:8642/mcp` anbietet (Streamable HTTP, Bearer-Token).

- Es nutzt dieselbe Datenbank, dieselben Bank-Zugänge und denselben Code wie die Hibiscus-Oberfläche.
- Die GUI-Installation bleibt unverändert: `build.sh` legt unter `dist/` eine Hülle um `~/jameica` an,
  in der nur dieses eine Plugin zusätzlich liegt. In `~/.jameica/plugins` wird nichts installiert.
- **GUI und Server können nicht gleichzeitig laufen** (Hibiscus öffnet die Datenbank exklusiv).

## Benutzung

```bash
./build.sh              # baut das Plugin (braucht JDK 17+, Jameica unter ~/jameica)
bin/fints-mcp start     # fragt das Jameica-Master-Passwort ab und startet den Server
bin/fints-mcp pin       # PIN eines Bank-Zugangs eingeben (nie über den Chat)
bin/fints-mcp url       # zeigt den Befehl zum Einbinden in Claude Code
bin/fints-mcp status | tan | logs [-f] | stop
bin/fints-mcp import <konto_id> <datei.csv> [--dry-run] [--date-shift <tage>]   # Umsatz-Export nachtragen
```

`start` fragt das Passwort ohne Terminal über ein Dialogfenster ab (zenity/kdialog).

`import` schließt Lücken, die die Bank per FinTS nicht mehr liefert (viele Banken geben nur rund 90 Tage zurück).
Schon vorhandene Buchungen werden übersprungen; `--dry-run` zeigt vorab, was übernommen würde. Zwei Formate:

- **apoBank** (`Datum;Name;Verwendungszweck;Auftragsart;Betrag;Saldo`, optional `Wertstellung`): In der Umsatzliste
  vor dem Export „Elemente pro Seite“ hochsetzen, sonst enthält die Datei nur die erste Seite.
- **DKB** (`Buchungsdatum;Wertstellung;Status;…`): Der Export nennt keinen Saldo je Buchung; er wird vom ersten
  vorhandenen Umsatz nach dem Exportzeitraum zurückgerechnet und an den Überschneidungen gegengeprüft. Das
  DKB-Banking rechnet Daten in die Zeitzone des Browsers um – steht die westlich von Deutschland, liegt jedes Datum
  einen Tag zu früh und `--date-shift 1` korrigiert das. Die Umsatzliste reicht nur begrenzt zurück; Älteres steht
  in den PDF-Kontoauszügen im Postfach.

Unbeaufsichtigter Start: `FINTS_MCP_PASSWORD_COMMAND="secret-tool lookup service jameica" bin/fints-mcp start`.

## Tools

| Tool | Zweck |
|------|-------|
| `list_accounts` | Konten mit ID, IBAN, Saldo |
| `list_transactions` | Umsätze aus dem lokalen Bestand; Filter nach Konto, Datum, Text, Richtung, Betrag, `since_id` |
| `sync_account` | Saldo und Umsätze jetzt bei der Bank abrufen; liefert die neuen Umsätze. `from` ruft ab einem Datum erneut ab |
| `add_bank_access` | Neuen Bank-Zugang (PIN/TAN) einrichten und dessen Konten anlegen; braucht BLZ und Benutzerkennung |
| `create_transfer` | Überweisung anlegen (`instant=true` für Echtzeit, `date` für Termin) |
| `execute_transfer` | Angelegte Überweisung an die Bank senden |
| `list_transfers`, `delete_transfer` | Angelegte Überweisungen ansehen bzw. löschen |
| `get_status`, `answer_prompt`, `cancel_job` | Laufenden Auftrag verfolgen, TAN/Empfängerprüfung beantworten, abbrechen |

Verlangt die Bank eine Freigabe, antwortet das Tool mit `state: "waiting_for_user"` und einem `prompt`
(TAN-Text, bei photoTAN/QR-TAN zusätzlich das Bild). Beantwortet wird per `answer_prompt` oder im
Terminal mit `bin/fints-mcp tan`. Freigaben in der Banking-App (Decoupled) werden automatisch abgewartet.

Eingehende Echtzeitüberweisungen erkennen: `sync_account`, dann in `neue_umsaetze` nach
`betrag > 0` und `echtzeit: true` (GV-Code 168) schauen; `since_id` vermeidet doppelte Verarbeitung.

## Sicherheit

Konfiguration: `~/.config/fints-mcp/config.properties` (wird beim ersten Start angelegt, Modus 600).

| Schlüssel | Standard | Bedeutung |
|-----------|----------|-----------|
| `token` | zufällig | Bearer-Token; wer es kennt, kann über den Server auf die Konten zugreifen |
| `bind`, `port` | `127.0.0.1`, `8642` | Nur lokal erreichbar lassen |
| `transfer.max_amount` | `1000.00` | Höchstbetrag je Überweisung |
| `transfer.daily_max` | `2500.00` | Summe aller am selben Tag ausgeführten Überweisungen |
| `transfer.allowed_ibans` | leer | Kommagetrennte Liste erlaubter Empfänger; leer = keine Einschränkung |
| `prompt.timeout_seconds` | `300` | Wartezeit auf TAN/Bestätigung, danach Abbruch |

- PINs laufen nie durch das Modell: nur `bin/fints-mcp pin`. Lehnt die Bank eine PIN ab, wird sie sofort
  verworfen (keine Wiederholung mit falscher PIN).
- Das Master-Passwort wird über eine anonyme Speicherdatei übergeben – nicht per Kommandozeile, nicht auf Platte.
- Weicht bei der Empfängerprüfung (VoP) der Name ab, wird nachgefragt; nur exakte Treffer laufen ohne Rückfrage durch.
- `add_bank_access` nimmt keine FinTS-Adresse entgegen, sie stammt immer aus der Bankenliste von Hibiscus. So lässt sich
  die PIN nicht an einen fremden Server umlenken. Schlägt die erste Anmeldung fehl, wird der Zugang wieder entfernt.
- Der Hibiscus-Oberfläche vorbehalten bleiben: Banken ohne hinterlegte FinTS-Adresse, ein zweiter Zugang mit derselben
  BLZ (er muss den Konten fest zugeordnet werden), Schlüsselwechsel und Chipkarten.

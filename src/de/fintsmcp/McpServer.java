package de.fintsmcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import de.willuhn.jameica.hbci.rmi.AuslandsUeberweisung;
import de.willuhn.logging.Logger;
import de.willuhn.util.ApplicationException;

/**
 * MCP über "Streamable HTTP" (JSON-RPC per POST auf /mcp), dazu zwei lokale
 * Endpunkte für das Kommandozeilenwerkzeug (PIN- und TAN-Eingabe am Modell vorbei).
 */
final class McpServer
{
  private static final List<String> PROTOCOLS = Arrays.asList("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
  private static final ObjectMapper JSON = new ObjectMapper();

  private HttpServer http;
  private ExecutorService pool;

  void start() throws IOException
  {
    InetSocketAddress addr = new InetSocketAddress(InetAddress.getByName(Config.bind()), Config.port());
    this.http = HttpServer.create(addr, 0);
    this.pool = Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r, "fints-mcp-http");
      t.setDaemon(true);
      // HBCI4Java findet seine Passport-Formate per ServiceLoader über den
      // Context-ClassLoader. Die Threads des JDK-HttpServers haben nur den
      // System-ClassLoader - ohne diese Zeile gilt jede Passport-Datei als
      // "unknown passport file format". Threads, die von hier aus gestartet
      // werden (Synchronisierung), erben die Einstellung.
      t.setContextClassLoader(de.willuhn.jameica.system.Application.getClassLoader());
      return t;
    });
    this.http.setExecutor(this.pool);
    this.http.createContext("/mcp", x -> handle(x, this::mcp));
    this.http.createContext("/local", x -> handle(x, this::local));
    this.http.start();
    Logger.info("fints-mcp: listening on http://" + Config.bind() + ":" + Config.port() + "/mcp");
  }

  void stop()
  {
    Prompts.cancel();
    if (this.http != null)
      this.http.stop(0);
    if (this.pool != null)
      this.pool.shutdownNow();
  }

  // ------------------------------------------------------------------ HTTP

  private interface Handler
  {
    void handle(HttpExchange x) throws Exception;
  }

  private void handle(HttpExchange x, Handler h)
  {
    try
    {
      // Schutz vor DNS-Rebinding und fremden Webseiten: Browser-Anfragen nur von lokal
      String origin = x.getRequestHeaders().getFirst("Origin");
      if (origin != null && !origin.matches("^https?://(localhost|127\\.0\\.0\\.1|\\[::1\\])(:\\d+)?$"))
      {
        send(x, 403, "text/plain", "forbidden origin");
        return;
      }
      String auth = x.getRequestHeaders().getFirst("Authorization");
      String expected = "Bearer " + Config.token();
      if (auth == null || !MessageDigest.isEqual(auth.trim().getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8)))
      {
        x.getResponseHeaders().set("WWW-Authenticate", "Bearer");
        send(x, 401, "text/plain", "unauthorized");
        return;
      }
      h.handle(x);
    }
    catch (Throwable t)
    {
      Logger.error("fints-mcp: request failed", t);
      try
      {
        send(x, 500, "text/plain", String.valueOf(t.getMessage()));
      }
      catch (Exception e)
      {
        // Verbindung bereits weg
      }
    }
    finally
    {
      x.close();
    }
  }

  private static void send(HttpExchange x, int code, String type, String body) throws IOException
  {
    byte[] data = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
    if (type != null)
      x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
    x.sendResponseHeaders(code, data.length == 0 ? -1 : data.length);
    if (data.length > 0)
    {
      try (OutputStream os = x.getResponseBody())
      {
        os.write(data);
      }
    }
  }

  private static JsonNode body(HttpExchange x) throws IOException
  {
    try (InputStream is = x.getRequestBody())
    {
      return JSON.readTree(is.readAllBytes());
    }
  }

  // ----------------------------------------------------- lokale Endpunkte

  private void local(HttpExchange x) throws Exception
  {
    String path = x.getRequestURI().getPath();
    Object result;
    try
    {
      if (path.equals("/local/status"))
      {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("passports", Bank.passports());
        Jobs.Job j = Jobs.current();
        m.put("job", j != null ? j.toMap() : null);
        Prompts.Prompt p = Prompts.current();
        m.put("prompt", p != null ? p.toMap() : null);
        result = m;
      }
      else if (path.equals("/local/pin") && "POST".equals(x.getRequestMethod()))
      {
        JsonNode b = body(x);
        String passport = b.path("passport").asText("");
        String pin = b.path("pin").asText("");
        if (passport.isEmpty() || pin.isEmpty())
          throw new IllegalArgumentException("passport und pin erforderlich");
        boolean known = false;
        for (Map<String, Object> m : Bank.passports())
          known |= passport.equals(m.get("passport"));
        if (!known)
          throw new IllegalArgumentException("Unbekannter Bank-Zugang: " + passport);
        Pins.set(passport, pin, b.path("save").asBoolean(false));
        Prompts.Prompt p = Prompts.current();
        if (p != null && "pin".equals(p.type) && passport.equals(p.passport))
          Prompts.answer(p.id, pin);
        result = Map.of("ok", true);
      }
      else if (path.equals("/local/answer") && "POST".equals(x.getRequestMethod()))
      {
        JsonNode b = body(x);
        Prompts.Prompt p = Prompts.current();
        if (p != null && "pin".equals(p.type))
          throw new IllegalArgumentException("Für die PIN bitte `fints-mcp pin` verwenden");
        Prompts.answer(b.path("prompt_id").asText(null), b.path("value").asText(""));
        result = Map.of("ok", true);
      }
      else if (path.equals("/local/import") && "POST".equals(x.getRequestMethod()))
      {
        JsonNode b = body(x);
        result = Bank.importTransactions(b.path("konto_id").asText(""), b.path("umsaetze"), b.path("dry_run").asBoolean(false));
      }
      else
      {
        send(x, 404, "text/plain", "not found");
        return;
      }
    }
    catch (IllegalArgumentException | IllegalStateException e)
    {
      send(x, 400, "application/json", JSON.writeValueAsString(Map.of("error", String.valueOf(e.getMessage()))));
      return;
    }
    send(x, 200, "application/json", JSON.writeValueAsString(result));
  }

  // ------------------------------------------------------------------- MCP

  private void mcp(HttpExchange x) throws Exception
  {
    if (!"POST".equals(x.getRequestMethod()))
    {
      // Kein serverseitiger Ereignisstrom, keine Sitzungen
      x.getResponseHeaders().set("Allow", "POST");
      send(x, 405, "text/plain", "method not allowed");
      return;
    }

    JsonNode in;
    try
    {
      in = body(x);
    }
    catch (Exception e)
    {
      send(x, 400, "application/json", JSON.writeValueAsString(error(null, -32700, "Parse error")));
      return;
    }

    if (in != null && in.isArray())
    {
      ArrayNode out = JSON.createArrayNode();
      for (JsonNode n : in)
      {
        ObjectNode r = rpc(n);
        if (r != null)
          out.add(r);
      }
      if (out.size() == 0)
        send(x, 202, null, null);
      else
        send(x, 200, "application/json", JSON.writeValueAsString(out));
      return;
    }

    ObjectNode out = rpc(in);
    if (out == null)
      send(x, 202, null, null);
    else
      send(x, 200, "application/json", JSON.writeValueAsString(out));
  }

  private static ObjectNode error(JsonNode id, int code, String message)
  {
    ObjectNode o = JSON.createObjectNode();
    o.put("jsonrpc", "2.0");
    o.set("id", id != null ? id : JSON.nullNode());
    o.putObject("error").put("code", code).put("message", message);
    return o;
  }

  /** @return die Antwort oder null bei Benachrichtigungen. */
  private ObjectNode rpc(JsonNode in)
  {
    if (in == null || !in.isObject() || !in.has("method"))
      return in != null && in.isObject() && !in.has("id") ? null : error(in != null ? in.get("id") : null, -32600, "Invalid Request");

    JsonNode id = in.get("id");
    String method = in.path("method").asText();
    JsonNode params = in.path("params");
    if (id == null)
      return null; // Benachrichtigung (z.B. notifications/initialized)

    ObjectNode out = JSON.createObjectNode();
    out.put("jsonrpc", "2.0");
    out.set("id", id);
    ObjectNode result = out.putObject("result");

    switch (method)
    {
      case "initialize":
      {
        String wanted = params.path("protocolVersion").asText("");
        result.put("protocolVersion", PROTOCOLS.contains(wanted) ? wanted : PROTOCOLS.get(0));
        result.putObject("capabilities").putObject("tools");
        result.putObject("serverInfo").put("name", "fints-mcp").put("title", "Hibiscus Banking (FinTS)").put("version", "0.1.0");
        result.put("instructions", Tools.INSTRUCTIONS);
        return out;
      }
      case "ping":
        return out;
      case "tools/list":
        result.set("tools", Tools.list());
        return out;
      case "tools/call":
      {
        String name = params.path("name").asText("");
        if (!Tools.exists(name))
          return error(id, -32602, "Unknown tool: " + name);
        callTool(name, params.path("arguments"), result);
        return out;
      }
      default:
        return error(id, -32601, "Method not found: " + method);
    }
  }

  private void callTool(String name, JsonNode args, ObjectNode result)
  {
    ArrayNode content = result.putArray("content");
    try
    {
      Object value = Tools.call(name, args);
      content.addObject().put("type", "text").put("text", JSON.writeValueAsString(value));

      // Bild einer offenen photoTAN/QR-TAN direkt mitliefern
      Prompts.Prompt p = Prompts.current();
      if (p != null && p.image != null && value instanceof Map && ((Map<?, ?>) value).containsKey("prompt"))
      {
        content.addObject().put("type", "image")
            .put("data", Base64.getEncoder().encodeToString(p.image))
            .put("mimeType", p.mime != null && !p.mime.isEmpty() ? p.mime : "image/png");
      }
    }
    catch (Throwable t)
    {
      Throwable cause = t;
      while (cause.getCause() != null && !(cause instanceof ApplicationException) && cause.getMessage() == null)
        cause = cause.getCause();
      boolean expected = cause instanceof IllegalArgumentException || cause instanceof IllegalStateException || cause instanceof ApplicationException;
      if (!expected)
        Logger.error("fints-mcp: tool " + name + " failed", t);
      String msg = cause.getMessage() != null ? cause.getMessage() : cause.toString();
      content.removeAll();
      content.addObject().put("type", "text").put("text", "Fehler: " + msg);
      result.put("isError", true);
    }
  }

  // ----------------------------------------------------------------- Tools

  static final class Tools
  {
    static final String INSTRUCTIONS =
        "Zugriff auf die Bankkonten des Nutzers über Hibiscus/FinTS. "
      + "list_transactions liest den lokalen Datenbestand; für aktuelle Daten vorher sync_account aufrufen "
      + "(nicht öfter als nötig - Banken drosseln häufige Abrufe). "
      + "Überweisungen laufen in zwei Schritten: create_transfer legt an, execute_transfer sendet an die Bank. "
      + "Überweisungen sind echte, in der Regel unwiderrufliche Zahlungen: vor execute_transfer Empfänger, IBAN, Betrag "
      + "und Zweck vom Nutzer bestätigen lassen, sofern er die Zahlung nicht genau so beauftragt hat. "
      + "Verlangt die Bank eine Freigabe, liefert das Tool state=waiting_for_user mit einem prompt: "
      + "dem Nutzer zeigen und mit answer_prompt beantworten. TANs und Bestätigungen der Empfängerprüfung "
      + "niemals selbst erfinden oder ohne Rückfrage erteilen. PINs werden nie über den Chat eingegeben.";

    private static final Map<String, ObjectNode> TOOLS = new LinkedHashMap<>();

    private static ObjectNode tool(String name, String description, boolean readOnly, String... props)
    {
      ObjectNode t = JSON.createObjectNode();
      t.put("name", name);
      t.put("description", description);
      ObjectNode schema = t.putObject("inputSchema");
      schema.put("type", "object");
      ObjectNode p = schema.putObject("properties");
      ArrayNode required = JSON.createArrayNode();
      // props: name, typ (mit "!" = Pflicht), Beschreibung
      for (int i = 0; i + 2 < props.length; i += 3)
      {
        String type = props[i + 1];
        boolean req = type.endsWith("!");
        if (req)
        {
          type = type.substring(0, type.length() - 1);
          required.add(props[i]);
        }
        p.putObject(props[i]).put("type", type).put("description", props[i + 2]);
      }
      if (required.size() > 0)
        schema.set("required", required);
      t.putObject("annotations").put("readOnlyHint", readOnly).put("destructiveHint", !readOnly && (name.equals("execute_transfer") || name.equals("delete_transfer")))
          .put("openWorldHint", !readOnly);
      TOOLS.put(name, t);
      return t;
    }

    private static final String WAIT = "Maximale Wartezeit in Sekunden auf das Ergebnis oder eine Rückfrage (Standard 45, höchstens 240)";

    static
    {
      tool("list_accounts", "Listet die in Hibiscus eingerichteten Konten mit ID, IBAN und zuletzt bekanntem Saldo.", true);
      tool("list_transactions",
          "Kontobewegungen aus dem lokalen Hibiscus-Datenbestand, neueste zuerst. Positive Beträge sind Eingänge. "
        + "Für frische Daten vorher sync_account aufrufen. Mit since_id lassen sich nur neue Umsätze abfragen. "
        + "Das Feld echtzeit=true markiert Echtzeitüberweisungen, vorgemerkt=true noch nicht gebuchte Umsätze "
        + "(vorgemerkte Umsätze erhalten bei jedem Abruf eine neue umsatz_id).", true,
          "konto_id", "string", "ID des Kontos; ohne Angabe alle Konten",
          "from", "string", "Frühestes Buchungsdatum JJJJ-MM-TT",
          "to", "string", "Spätestes Buchungsdatum JJJJ-MM-TT",
          "since_id", "integer", "Nur Umsätze mit umsatz_id größer als dieser Wert",
          "text", "string", "Suchtext in Gegenkonto-Name, IBAN, Verwendungszweck, End-to-End-ID",
          "direction", "string", "in = nur Eingänge, out = nur Ausgänge",
          "min_amount", "number", "Mindestbetrag (absolut)",
          "max_amount", "number", "Höchstbetrag (absolut)",
          "limit", "integer", "Maximale Anzahl (Standard 50, höchstens 500)");
      tool("sync_account",
          "Ruft Saldo und neue Umsätze eines Kontos jetzt bei der Bank ab und liefert die neu hinzugekommenen Umsätze. "
        + "Kann eine Rückfrage auslösen (state=waiting_for_user).", false,
          "konto_id", "string!", "ID des Kontos",
          "from", "string", "Umsätze ab diesem Datum JJJJ-MM-TT erneut abrufen, um eine Lücke zu schließen "
                          + "(ohne Angabe: ab dem letzten Abruf). Die Bank kann den Zeitraum begrenzen oder eine Freigabe verlangen.",
          "wait_seconds", "integer", WAIT);
      tool("list_transfers", "Listet in Hibiscus angelegte SEPA-Überweisungen, neueste zuerst.", true,
          "open_only", "boolean", "Nur noch nicht ausgeführte Überweisungen",
          "limit", "integer", "Maximale Anzahl (Standard 20)");
      tool("create_transfer",
          "Legt eine SEPA-Überweisung in Hibiscus an, ohne sie auszuführen. Liefert die transfer_id für execute_transfer. "
        + "Es gelten die konfigurierten Limits (Betrag pro Überweisung, Tagessumme, optional erlaubte IBANs).", false,
          "konto_id", "string!", "ID des eigenen Kontos, von dem überwiesen wird",
          "name", "string!", "Name des Empfängers (wird von der Bank gegen die IBAN geprüft)",
          "iban", "string!", "IBAN des Empfängers",
          "bic", "string", "BIC des Empfängers (optional)",
          "amount", "string!", "Betrag in EUR mit Punkt als Dezimaltrenner, z.B. \"12.50\"",
          "purpose", "string!", "Verwendungszweck (max. 140 Zeichen)",
          "instant", "boolean", "true = Echtzeitüberweisung (Standard false)",
          "date", "string", "Ausführungsdatum JJJJ-MM-TT für eine Terminüberweisung; ohne Angabe sofort",
          "end_to_end_id", "string", "Optionale End-to-End-Referenz");
      tool("execute_transfer",
          "Sendet eine angelegte Überweisung an die Bank. ECHTE ZAHLUNG, nicht widerrufbar. "
        + "Meist folgt eine Rückfrage (TAN, App-Freigabe oder Empfängerprüfung) als state=waiting_for_user.", false,
          "transfer_id", "string!", "ID aus create_transfer",
          "wait_seconds", "integer", WAIT);
      tool("delete_transfer", "Löscht eine noch nicht ausgeführte Überweisung aus Hibiscus.", false,
          "transfer_id", "string!", "ID der Überweisung");
      tool("get_status",
          "Zustand des laufenden bzw. letzten Bank-Auftrags: running, waiting_for_user (mit prompt), done, "
        + "done_with_errors, error oder cancelled. Wartet optional auf eine Änderung.", true,
          "wait_seconds", "integer", "Wartezeit in Sekunden (Standard 0, höchstens 240)");
      tool("answer_prompt",
          "Beantwortet die offene Rückfrage der Bank und wartet auf den Fortgang. "
        + "TAN-Rückfragen: value=<TAN>. Auswahl: value=<ID der Option>. Empfängerprüfung (vop): approve=true/false - "
        + "nur nach ausdrücklicher Entscheidung des Nutzers.", false,
          "prompt_id", "string", "ID der Rückfrage (aus prompt.prompt_id)",
          "value", "string", "TAN bzw. gewählte Option",
          "approve", "boolean", "Entscheidung bei der Empfängerprüfung",
          "wait_seconds", "integer", WAIT);
      tool("add_bank_access",
          "Richtet einen neuen Bank-Zugang (PIN/TAN) ein und legt die von der Bank gemeldeten Konten in Hibiscus an. "
        + "Nur auf ausdrücklichen Wunsch des Nutzers. Die FinTS-Adresse stammt aus der Bankenliste von Hibiscus. "
        + "Es folgen Rückfragen (state=waiting_for_user): die PIN gibt der Nutzer im Terminal ein, dann ggf. TAN-Verfahren, "
        + "TAN-Medium und Freigabe. Schlägt die Anmeldung fehl, wird der Zugang wieder entfernt. "
        + "Danach mit sync_account die Umsätze abrufen.", false,
          "blz", "string!", "Bankleitzahl (8 Ziffern; in der IBAN die Stellen 5 bis 12)",
          "user_id", "string", "Benutzerkennung des Online-Bankings (Anmeldename bzw. Legitimations-ID), nie die PIN; "
                             + "ohne Angabe wird nachgefragt",
          "customer_id", "string", "Kundenkennung, falls die Bank eine eigene vergibt (Standard: wie user_id)",
          "bezeichnung", "string", "Name des Zugangs in Hibiscus (Standard: Name der Bank)",
          "wait_seconds", "integer", WAIT);
      tool("cancel_job", "Bricht den laufenden Bank-Auftrag ab (z.B. wenn der Nutzer keine TAN eingeben möchte).", false);
      if (Config.devTools())
        tool("dev_create_offline_account", "Nur für Tests: legt ein Offline-Konto an.", false,
            "name", "string!", "Inhaber", "iban", "string!", "IBAN", "bic", "string!", "BIC");
    }

    static ArrayNode list()
    {
      ArrayNode a = JSON.createArrayNode();
      TOOLS.values().forEach(a::add);
      return a;
    }

    static boolean exists(String name)
    {
      return TOOLS.containsKey(name);
    }

    private static String str(JsonNode args, String key)
    {
      JsonNode n = args.path(key);
      return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static BigDecimal num(JsonNode args, String key)
    {
      String s = str(args, key);
      if (s == null || s.trim().isEmpty())
        return null;
      try
      {
        return new BigDecimal(s.trim());
      }
      catch (NumberFormatException e)
      {
        throw new IllegalArgumentException(key + " ist keine gültige Zahl (Punkt als Dezimaltrenner): " + s);
      }
    }

    private static int wait(JsonNode args, int def)
    {
      return Math.max(0, Math.min(240, args.path("wait_seconds").asInt(def)));
    }

    /** Zustand des Auftrags samt Ergebnisdaten. */
    private static Map<String, Object> status(Jobs.Job job) throws Exception
    {
      Map<String, Object> m = job.toMap();
      if (job.finished())
      {
        if ("sync".equals(job.kind))
        {
          m.put("konto", Bank.toMap(Bank.konto(job.kontoId)));
          m.put("neue_umsaetze", Bank.transactions(job.kontoId, null, null, job.lastUmsatzId, null, null, null, null, 500));
        }
        else if (job.transferId != null)
        {
          try
          {
            AuslandsUeberweisung u = Bank.transfer(job.transferId);
            m.put("transfer", Bank.toMap(u));
            if (!u.ausgefuehrt())
              m.put("hinweis", "Die Überweisung wurde NICHT ausgeführt.");
          }
          catch (IllegalArgumentException e)
          {
            m.put("hinweis", "Die Überweisung existiert nicht mehr.");
          }
        }
      }
      else if (!m.containsKey("prompt"))
      {
        m.put("hinweis", "Der Auftrag läuft noch - mit get_status (wait_seconds) weiter abfragen.");
      }
      return m;
    }

    static Object call(String name, JsonNode args) throws Exception
    {
      switch (name)
      {
        case "list_accounts":
          return Map.of("konten", Bank.accounts());

        case "list_transactions":
        {
          String from = str(args, "from");
          String to = str(args, "to");
          String dir = str(args, "direction");
          if (dir != null && !dir.isEmpty() && !dir.equals("in") && !dir.equals("out"))
            throw new IllegalArgumentException("direction muss in oder out sein");
          int limit = Math.max(1, Math.min(500, args.path("limit").asInt(50)));
          List<Map<String, Object>> list = Bank.transactions(str(args, "konto_id"),
              from != null && !from.isEmpty() ? Bank.parseDate(from) : null,
              to != null && !to.isEmpty() ? Bank.parseDate(to) : null,
              args.hasNonNull("since_id") ? args.get("since_id").asInt() : null,
              str(args, "text"), num(args, "min_amount"), num(args, "max_amount"), dir, limit);
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("anzahl", list.size());
          if (list.size() == limit)
            m.put("hinweis", "Limit erreicht - es kann weitere Umsätze geben.");
          m.put("umsaetze", list);
          return m;
        }

        case "sync_account":
        {
          String from = args.path("from").asText("").trim();
          Jobs.Job job = Bank.sync(str(args, "konto_id"), from.isEmpty() ? null : Bank.parseDate(from));
          Jobs.await(job, wait(args, 45));
          return status(job);
        }

        case "list_transfers":
          return Map.of("ueberweisungen", Bank.transfers(args.path("open_only").asBoolean(false),
              Math.max(1, Math.min(200, args.path("limit").asInt(20)))));

        case "create_transfer":
        {
          BigDecimal amount = num(args, "amount");
          if (amount == null)
            throw new IllegalArgumentException("amount fehlt");
          if (amount.stripTrailingZeros().scale() > 2)
            throw new IllegalArgumentException("amount darf höchstens zwei Nachkommastellen haben");
          String date = str(args, "date");
          AuslandsUeberweisung u = Bank.createTransfer(str(args, "konto_id"), str(args, "name"), str(args, "iban"),
              str(args, "bic"), amount, str(args, "purpose"), args.path("instant").asBoolean(false),
              date != null && !date.isEmpty() ? Bank.parseDate(date) : null, str(args, "end_to_end_id"));
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("transfer", Bank.toMap(u));
          m.put("hinweis", "Angelegt, noch nicht ausgeführt. Nach Bestätigung durch den Nutzer: execute_transfer.");
          return m;
        }

        case "execute_transfer":
        {
          Jobs.Job job = Bank.executeTransfer(str(args, "transfer_id"));
          Jobs.await(job, wait(args, 45));
          return status(job);
        }

        case "delete_transfer":
          return Bank.deleteTransfer(str(args, "transfer_id"));

        case "get_status":
        {
          Jobs.Job job = Jobs.current();
          if (job == null)
            return Map.of("state", "idle", "hinweis", "Seit dem Start des Servers wurde kein Auftrag ausgeführt.");
          // Auf eine Änderung warten: Ende des Auftrags oder eine (neue) Rückfrage
          Prompts.Prompt before = Prompts.current();
          long end = System.currentTimeMillis() + wait(args, 0) * 1000L;
          while (System.currentTimeMillis() < end && !job.finished() && Prompts.current() == before)
            Thread.sleep(200);
          return status(job);
        }

        case "answer_prompt":
        {
          Prompts.Prompt p = Prompts.current();
          if (p == null)
            throw new IllegalStateException("Es ist keine Rückfrage offen");
          String value;
          if ("pin".equals(p.type))
            throw new IllegalArgumentException("PINs werden nicht über MCP angenommen. Der Nutzer muss im Terminal `bin/fints-mcp pin` ausführen.");
          if ("vop".equals(p.type))
          {
            if (!args.hasNonNull("approve"))
              throw new IllegalArgumentException("Für die Empfängerprüfung ist approve=true oder approve=false erforderlich");
            value = Boolean.toString(args.get("approve").asBoolean());
          }
          else
          {
            value = str(args, "value");
            if (value == null || value.trim().isEmpty())
              throw new IllegalArgumentException("value fehlt");
          }
          Prompts.answer(str(args, "prompt_id"), value);
          Jobs.Job job = Jobs.current();
          if (job == null)
            return Map.of("ok", true);
          // Kurz warten, bis der HBCI-Thread die Antwort übernommen hat
          long end = System.currentTimeMillis() + 3000;
          while (Prompts.current() == p && System.currentTimeMillis() < end)
            Thread.sleep(50);
          Jobs.await(job, wait(args, 45));
          return status(job);
        }

        case "add_bank_access":
        {
          Jobs.Job job = BankSetup.start(str(args, "blz"), str(args, "user_id"), str(args, "customer_id"), str(args, "bezeichnung"));
          Jobs.await(job, wait(args, 45));
          return status(job);
        }

        case "cancel_job":
        {
          Jobs.Job job = Jobs.current();
          if (job == null || job.finished())
            return Map.of("state", "idle", "hinweis", "Es läuft kein Auftrag.");
          job.cancel();
          Prompts.cancel();
          // Nicht Jobs.await: das kehrt schon zurück, solange die Rückfrage noch offen ist
          long end = System.currentTimeMillis() + 20000;
          while (!job.finished() && System.currentTimeMillis() < end)
            Thread.sleep(100);
          return status(job);
        }

        case "dev_create_offline_account":
          return Bank.createOfflineAccount(str(args, "name"), str(args, "iban"), str(args, "bic"));

        default:
          throw new IllegalArgumentException("Unbekanntes Tool: " + name);
      }
    }
  }
}

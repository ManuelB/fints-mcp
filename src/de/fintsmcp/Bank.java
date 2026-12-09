package de.fintsmcp;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.willuhn.datasource.GenericIterator;
import de.willuhn.datasource.rmi.DBIterator;
import de.willuhn.datasource.rmi.ObjectNotFoundException;
import de.willuhn.jameica.hbci.Settings;
import de.willuhn.jameica.hbci.passports.pintan.PinTanConfigFactory;
import de.willuhn.jameica.hbci.passports.pintan.rmi.PinTanConfig;
import de.willuhn.jameica.hbci.rmi.AuslandsUeberweisung;
import de.willuhn.jameica.hbci.rmi.Konto;
import de.willuhn.jameica.hbci.rmi.Umsatz;
import de.willuhn.jameica.hbci.server.UmsatzUtil;
import de.willuhn.jameica.hbci.server.VerwendungszweckUtil;
import de.willuhn.jameica.hbci.synchronize.SynchronizeBackend;
import de.willuhn.jameica.hbci.synchronize.SynchronizeEngine;
import de.willuhn.jameica.hbci.synchronize.jobs.SynchronizeJob;
import de.willuhn.jameica.hbci.synchronize.jobs.SynchronizeJobKontoauszug;
import de.willuhn.jameica.hbci.synchronize.jobs.SynchronizeJobSepaUeberweisung;
import de.willuhn.jameica.services.BeanService;
import de.willuhn.jameica.system.Application;

/**
 * Zugriff auf die Hibiscus-Daten und Auslösen von Bank-Aufträgen.
 */
final class Bank
{
  private Bank() {}

  private static SimpleDateFormat iso()
  {
    return new SimpleDateFormat("yyyy-MM-dd");
  }

  private static String date(Date d)
  {
    return d != null ? iso().format(d) : null;
  }

  static Date parseDate(String s)
  {
    try
    {
      SimpleDateFormat f = iso();
      f.setLenient(false);
      return f.parse(s.trim());
    }
    catch (Exception e)
    {
      throw new IllegalArgumentException("Ungültiges Datum (erwartet JJJJ-MM-TT): " + s);
    }
  }

  private static BigDecimal money(double d)
  {
    return BigDecimal.valueOf(d).setScale(2, RoundingMode.HALF_UP);
  }

  private static String iban(String s)
  {
    return s != null ? s.replaceAll("\\s", "").toUpperCase() : null;
  }

  private static SynchronizeEngine engine()
  {
    BeanService bs = (BeanService) Application.getBootLoader().getBootable(BeanService.class);
    return bs.get(SynchronizeEngine.class);
  }

  // ---------------------------------------------------------------- Konten

  static Konto konto(String id) throws Exception
  {
    if (id == null || id.trim().isEmpty())
      throw new IllegalArgumentException("konto_id fehlt (siehe list_accounts)");
    try
    {
      return (Konto) Settings.getDBService().createObject(Konto.class, id.trim());
    }
    catch (ObjectNotFoundException e)
    {
      throw new IllegalArgumentException("Konto mit der ID " + id + " nicht gefunden (siehe list_accounts)");
    }
  }

  static Map<String, Object> toMap(Konto k) throws Exception
  {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("konto_id", k.getID());
    m.put("bezeichnung", k.getBezeichnung());
    m.put("inhaber", k.getName());
    m.put("iban", k.getIban());
    m.put("bic", k.getBic());
    m.put("waehrung", k.getWaehrung());
    m.put("saldo", money(k.getSaldo()));
    double available = k.getSaldoAvailable();
    if (!Double.isNaN(available))
      m.put("saldo_verfuegbar", money(available));
    m.put("saldo_stand", k.getSaldoDatum() != null ? new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").format(k.getSaldoDatum()) : null);
    if (k.hasFlag(Konto.FLAG_DISABLED)) m.put("deaktiviert", true);
    if (k.hasFlag(Konto.FLAG_OFFLINE)) m.put("offline", true);
    return m;
  }

  static List<Map<String, Object>> accounts() throws Exception
  {
    List<Map<String, Object>> result = new ArrayList<>();
    DBIterator<Konto> it = Settings.getDBService().createList(Konto.class);
    it.setOrder("ORDER BY id");
    while (it.hasNext())
      result.add(toMap(it.next()));
    return result;
  }

  /** Die PIN/TAN-Zugänge - für die PIN-Eingabe im Terminal. */
  static List<Map<String, Object>> passports() throws Exception
  {
    List<Map<String, Object>> result = new ArrayList<>();
    GenericIterator it = PinTanConfigFactory.getConfigs();
    while (it.hasNext())
    {
      PinTanConfig c = (PinTanConfig) it.next();
      String file = new java.io.File(c.getFilename()).getName();
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("passport", file);
      m.put("bezeichnung", c.getBezeichnung());
      m.put("blz", c.getBLZ());
      List<String> konten = new ArrayList<>();
      Konto[] list = c.getKonten();
      if (list != null)
      {
        for (Konto k : list)
          konten.add(k.getLongName());
      }
      m.put("konten", konten);
      m.put("pin_vorhanden", Pins.has(file));
      result.add(m);
    }
    return result;
  }

  // --------------------------------------------------------------- Umsätze

  static Map<String, Object> toMap(Umsatz u) throws Exception
  {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("umsatz_id", Integer.parseInt(u.getID()));
    m.put("konto_id", u.getKonto().getID());
    m.put("datum", date(u.getDatum()));
    m.put("valuta", date(u.getValuta()));
    m.put("betrag", money(u.getBetrag()));
    m.put("gegenkonto_name", u.getGegenkontoName());
    m.put("gegenkonto_iban", u.getGegenkontoNummer());
    m.put("gegenkonto_bic", u.getGegenkontoBLZ());
    m.put("zweck", VerwendungszweckUtil.toString(u, " "));
    m.put("art", u.getArt());
    m.put("gv_code", u.getGvCode());
    m.put("end_to_end_id", u.getEndToEndId());
    m.put("transaction_id", u.getTransactionId());
    m.put("saldo", money(u.getSaldo()));
    String art = u.getArt() != null ? u.getArt().toUpperCase() : "";
    // GVC 168 = Echtzeit-Gutschrift, 118 = Echtzeit-Überweisung (Belastung)
    if ("168".equals(u.getGvCode()) || "118".equals(u.getGvCode()) || art.contains("ECHTZEIT") || art.contains("INSTANT"))
      m.put("echtzeit", true);
    if (u.hasFlag(Umsatz.FLAG_NOTBOOKED))
      m.put("vorgemerkt", true);
    m.values().removeIf(v -> v == null || "".equals(v));
    return m;
  }

  static int lastUmsatzId(Konto k) throws Exception
  {
    DBIterator<Umsatz> it = Settings.getDBService().createList(Umsatz.class);
    it.addFilter("konto_id = " + Integer.parseInt(k.getID()));
    it.setOrder("ORDER BY id DESC");
    it.setLimit(1);
    return it.hasNext() ? Integer.parseInt(it.next().getID()) : 0;
  }

  static List<Map<String, Object>> transactions(String kontoId, Date from, Date to, Integer sinceId, String text,
      BigDecimal min, BigDecimal max, String direction, int limit) throws Exception
  {
    DBIterator<Umsatz> it = UmsatzUtil.getUmsaetzeBackwards();
    if (kontoId != null && !kontoId.trim().isEmpty())
      it.addFilter("konto_id = " + Integer.parseInt(konto(kontoId).getID()));
    if (from != null)
      it.addFilter("datum >= ?", new java.sql.Date(from.getTime()));
    if (to != null)
      it.addFilter("datum <= ?", new java.sql.Date(to.getTime()));
    if (sinceId != null)
      it.addFilter("id > " + sinceId.intValue());

    String needle = text != null && !text.trim().isEmpty() ? text.trim().toLowerCase() : null;
    List<Map<String, Object>> result = new ArrayList<>();
    while (it.hasNext() && result.size() < limit)
    {
      Umsatz u = it.next();
      BigDecimal betrag = money(u.getBetrag());
      if ("in".equals(direction) && betrag.signum() <= 0) continue;
      if ("out".equals(direction) && betrag.signum() >= 0) continue;
      if (min != null && betrag.abs().compareTo(min) < 0) continue;
      if (max != null && betrag.abs().compareTo(max) > 0) continue;
      if (needle != null)
      {
        String hay = String.join(" ", Arrays.asList(
            String.valueOf(u.getGegenkontoName()), String.valueOf(u.getGegenkontoNummer()),
            String.valueOf(VerwendungszweckUtil.toString(u, " ")), String.valueOf(u.getEndToEndId()),
            String.valueOf(u.getArt()))).toLowerCase();
        if (!hay.contains(needle)) continue;
      }
      result.add(toMap(u));
    }
    return result;
  }

  /** Ruft Saldo und Umsätze des Kontos bei der Bank ab. */
  static Jobs.Job sync(String kontoId, Date from) throws Exception
  {
    Konto k = konto(kontoId);
    // Hibiscus ruft Umsätze ab dem Datum des letzten Saldos ab.
    final Date before = k.getSaldoDatum();
    if (from != null)
    {
      // Nur im Speicher: der Umsatz-Auftrag liest das Datum aus diesem Objekt.
      ((de.willuhn.datasource.db.AbstractDBObject) k).setAttribute("saldo_datum", from);
    }
    SynchronizeEngine engine = engine();
    Class<SynchronizeJobKontoauszug> type = SynchronizeJobKontoauszug.class;
    SynchronizeBackend backend = engine.getBackend(type, k);
    SynchronizeJob job = backend.create(type, k);
    // Der Kontoauszug-Auftrag liest sein Konto aus dem Kontext, nicht aus getKonto()
    job.setContext(SynchronizeJob.CTX_ENTITY, k);
    job.setContext(SynchronizeJobKontoauszug.CTX_FORCE_SALDO, true);
    job.setContext(SynchronizeJobKontoauszug.CTX_FORCE_UMSATZ, true);
    final Jobs.Job j = Jobs.start(new Jobs.Job("sync", k.getID(), null, lastUmsatzId(k)), backend, Arrays.asList(job));
    final Date target = from != null ? from : before;
    final String id = k.getID();
    Thread t = new Thread(() -> keepStartDate(j, id, target), "fints-mcp-sync-guard");
    t.setDaemon(true);
    t.start();
    return j;
  }

  /**
   * Der Saldo-Abruf setzt das Saldo-Datum auf "jetzt", auch wenn der Umsatz-Abruf
   * danach scheitert (z. B. fehlende Freigabe). Der nächste Abruf würde dann erst
   * ab heute fragen und die Zwischenzeit auslassen. Deshalb wird das Datum nach
   * einem nicht fehlerfreien Lauf zurückgesetzt.
   */
  private static void keepStartDate(Jobs.Job j, String kontoId, Date target)
  {
    try
    {
      while (!j.finished())
        Thread.sleep(500);
      if (target == null || "done".equals(j.state()))
        return;
      Konto k = konto(kontoId);
      Date now = k.getSaldoDatum();
      if (now != null && now.after(target))
      {
        ((de.willuhn.datasource.db.AbstractDBObject) k).setAttribute("saldo_datum", target);
        k.store();
        de.willuhn.logging.Logger.info("fints-mcp: sync not successful - start date for next sync stays at " + target);
      }
    }
    catch (Exception e)
    {
      de.willuhn.logging.Logger.error("fints-mcp: unable to restore start date", e);
    }
  }

  /**
   * Übernimmt Umsätze aus einem Export des Online-Bankings in den lokalen Bestand,
   * um Lücken zu schließen, die die Bank per FinTS nicht mehr liefert. Bereits
   * vorhandene Buchungen (gleiches Datum, gleicher Betrag, gleicher Saldo) werden
   * übersprungen. Nur über den lokalen Endpunkt erreichbar, nicht über MCP.
   */
  static Map<String, Object> importTransactions(String kontoId, com.fasterxml.jackson.databind.JsonNode rows, boolean dryRun) throws Exception
  {
    Konto k = konto(kontoId);
    if (rows == null || !rows.isArray() || rows.size() == 0)
      throw new IllegalArgumentException("umsaetze fehlt oder ist leer");

    // Gezählt, nicht nur gemerkt: zwei echte Buchungen können in Datum, Betrag und Saldo übereinstimmen.
    Map<String, Integer> known = new java.util.HashMap<>();
    DBIterator<Umsatz> it = Settings.getDBService().createList(Umsatz.class);
    it.addFilter("konto_id = " + Integer.parseInt(k.getID()));
    while (it.hasNext())
    {
      Umsatz u = it.next();
      known.merge(date(u.getDatum()) + "|" + money(u.getBetrag()) + "|" + money(u.getSaldo()), 1, Integer::sum);
    }

    int added = 0, skipped = 0;
    for (com.fasterxml.jackson.databind.JsonNode r : rows)
    {
      Date datum = parseDate(r.path("datum").asText(""));
      if (!r.path("betrag").isNumber() || !r.path("saldo").isNumber())
        throw new IllegalArgumentException("betrag und saldo müssen Zahlen sein (" + r.path("datum").asText() + ")");
      double betrag = r.path("betrag").asDouble();
      double saldo = r.path("saldo").asDouble();
      String key = date(datum) + "|" + money(betrag) + "|" + money(saldo);
      Integer left = known.get(key);
      if (left != null && left > 0)
      {
        known.put(key, left - 1);
        skipped++;
        continue;
      }
      added++;
      if (dryRun)
        continue;
      Umsatz u = (Umsatz) Settings.getDBService().createObject(Umsatz.class, null);
      u.setKonto(k);
      u.setDatum(datum);
      String valuta = r.path("valuta").asText("").trim();
      u.setValuta(valuta.isEmpty() ? datum : parseDate(valuta));
      String gegenIban = iban(r.path("gegenkonto_iban").asText(""));
      if (gegenIban != null && !gegenIban.isEmpty()) u.setGegenkontoNummer(gegenIban);
      u.setBetrag(betrag);
      u.setSaldo(saldo);
      String name = r.path("name").asText("").replaceAll("\\s+", " ").trim();
      u.setGegenkontoName(name.length() > 70 ? name.substring(0, 70) : name);
      String[] lines = VerwendungszweckUtil.rewrap(35, r.path("zweck").asText("").replaceAll("\\s+", " ").trim());
      if (lines.length > 0) u.setZweck(lines[0]);
      if (lines.length > 1) u.setZweck2(lines[1]);
      if (lines.length > 2) u.setWeitereVerwendungszwecke(Arrays.copyOfRange(lines, 2, lines.length));
      String art = r.path("art").asText("").trim();
      if (!art.isEmpty()) u.setArt(art);
      u.setKommentar(r.path("kommentar").asText("Import aus dem Online-Banking (fints-mcp)"));
      u.store();
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("konto_id", k.getID());
    m.put("neu", added);
    m.put("schon_vorhanden", skipped);
    m.put("dry_run", dryRun);
    return m;
  }

  // ---------------------------------------------------------- Überweisungen

  static AuslandsUeberweisung transfer(String id) throws Exception
  {
    if (id == null || id.trim().isEmpty())
      throw new IllegalArgumentException("transfer_id fehlt");
    try
    {
      return (AuslandsUeberweisung) Settings.getDBService().createObject(AuslandsUeberweisung.class, id.trim());
    }
    catch (ObjectNotFoundException e)
    {
      throw new IllegalArgumentException("Überweisung mit der ID " + id + " nicht gefunden");
    }
  }

  static Map<String, Object> toMap(AuslandsUeberweisung u) throws Exception
  {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("transfer_id", u.getID());
    m.put("konto_id", u.getKonto().getID());
    m.put("konto", u.getKonto().getLongName());
    m.put("empfaenger_name", u.getGegenkontoName());
    m.put("empfaenger_iban", u.getGegenkontoNummer());
    m.put("empfaenger_bic", u.getGegenkontoBLZ());
    m.put("betrag", money(u.getBetrag()));
    m.put("zweck", u.getZweck());
    m.put("end_to_end_id", u.getEndtoEndId());
    m.put("termin", date(u.getTermin()));
    m.put("echtzeit", u.isInstantPayment());
    m.put("terminueberweisung", u.isTerminUeberweisung());
    m.put("ausgefuehrt", u.ausgefuehrt());
    if (u.getAusfuehrungsdatum() != null)
      m.put("ausgefuehrt_am", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").format(u.getAusfuehrungsdatum()));
    m.values().removeIf(v -> v == null || "".equals(v));
    return m;
  }

  static List<Map<String, Object>> transfers(boolean openOnly, int limit) throws Exception
  {
    DBIterator<AuslandsUeberweisung> it = Settings.getDBService().createList(AuslandsUeberweisung.class);
    if (openOnly)
      it.addFilter("(ausgefuehrt is null or ausgefuehrt = 0)");
    it.setOrder("ORDER BY id DESC");
    List<Map<String, Object>> result = new ArrayList<>();
    while (it.hasNext() && result.size() < limit)
      result.add(toMap(it.next()));
    return result;
  }

  /** Prüft Betrags- und Empfängergrenzen aus der Konfiguration. */
  private static void checkLimits(BigDecimal betrag, String iban, String skipId) throws Exception
  {
    if (betrag.signum() <= 0)
      throw new IllegalArgumentException("Der Betrag muss größer als 0 sein");
    if (betrag.compareTo(Config.maxAmount()) > 0)
      throw new IllegalArgumentException("Betrag " + betrag + " EUR übersteigt das Limit pro Überweisung von "
          + Config.maxAmount() + " EUR (transfer.max_amount in " + Config.FILE + ")");

    Set<String> allowed = Config.allowedIbans();
    if (!allowed.isEmpty() && !allowed.contains(iban))
      throw new IllegalArgumentException("Die IBAN " + iban + " steht nicht in der Liste erlaubter Empfänger "
          + "(transfer.allowed_ibans in " + Config.FILE + ")");

    // Tagessumme: heute bereits ausgeführte Überweisungen
    Calendar cal = Calendar.getInstance();
    cal.set(Calendar.HOUR_OF_DAY, 0);
    cal.set(Calendar.MINUTE, 0);
    cal.set(Calendar.SECOND, 0);
    cal.set(Calendar.MILLISECOND, 0);
    Date today = cal.getTime();
    BigDecimal sum = betrag;
    DBIterator<AuslandsUeberweisung> it = Settings.getDBService().createList(AuslandsUeberweisung.class);
    it.addFilter("ausgefuehrt = 1");
    it.setOrder("ORDER BY id DESC");
    it.setLimit(500);
    while (it.hasNext())
    {
      AuslandsUeberweisung u = it.next();
      Date d = u.getAusfuehrungsdatum();
      if (d != null && !d.before(today) && !u.getID().equals(skipId))
        sum = sum.add(money(u.getBetrag()));
    }
    if (sum.compareTo(Config.dailyMax()) > 0)
      throw new IllegalArgumentException("Mit dieser Überweisung würde das Tageslimit von " + Config.dailyMax()
          + " EUR überschritten (heute inkl. dieser: " + sum + " EUR; transfer.daily_max in " + Config.FILE + ")");
  }

  /** Legt die Überweisung in Hibiscus an, führt sie aber noch nicht aus. */
  static AuslandsUeberweisung createTransfer(String kontoId, String name, String ibanRaw, String bic, BigDecimal betrag,
      String zweck, boolean instant, Date termin, String endToEndId) throws Exception
  {
    Konto k = konto(kontoId);
    String iban = iban(ibanRaw);
    if (name == null || name.trim().isEmpty())
      throw new IllegalArgumentException("Name des Empfängers fehlt");
    if (iban == null || iban.isEmpty())
      throw new IllegalArgumentException("IBAN des Empfängers fehlt");
    betrag = betrag.setScale(2, RoundingMode.UNNECESSARY);
    checkLimits(betrag, iban, null);

    AuslandsUeberweisung u = (AuslandsUeberweisung) Settings.getDBService().createObject(AuslandsUeberweisung.class, null);
    u.setKonto(k);
    u.setGegenkontoName(name.trim());
    u.setGegenkontoNummer(iban);
    if (bic != null && !bic.trim().isEmpty())
      u.setGegenkontoBLZ(bic.replaceAll("\\s", "").toUpperCase());
    u.setBetrag(betrag.doubleValue());
    u.setZweck(zweck != null ? zweck.trim() : null);
    if (endToEndId != null && !endToEndId.trim().isEmpty())
      u.setEndtoEndId(endToEndId.trim());

    Date today = parseDate(iso().format(new Date()));
    if (termin != null && termin.after(today))
    {
      if (instant)
        throw new IllegalArgumentException("Eine Echtzeitüberweisung kann nicht terminiert werden");
      u.setTermin(termin);
      u.setTerminUeberweisung(true); // bankseitige Terminüberweisung
    }
    else
    {
      u.setTermin(today);
      u.setInstantPayment(instant);
    }
    u.store(); // prüft IBAN, BIC, Zweck usw.
    return u;
  }

  /** Sendet die angelegte Überweisung an die Bank. */
  static Jobs.Job executeTransfer(String id) throws Exception
  {
    AuslandsUeberweisung u = transfer(id);
    if (u.ausgefuehrt())
      throw new IllegalArgumentException("Die Überweisung " + id + " wurde bereits ausgeführt");
    checkLimits(money(u.getBetrag()), iban(u.getGegenkontoNummer()), u.getID());

    Konto k = u.getKonto();
    SynchronizeEngine engine = engine();
    Class<SynchronizeJobSepaUeberweisung> type = SynchronizeJobSepaUeberweisung.class;
    SynchronizeBackend backend = engine.getBackend(type, k);
    SynchronizeJob job = backend.create(type, k);
    job.setContext(SynchronizeJob.CTX_ENTITY, u);
    return Jobs.start(new Jobs.Job("transfer", k.getID(), u.getID(), 0), backend, Arrays.asList(job));
  }

  static Map<String, Object> deleteTransfer(String id) throws Exception
  {
    AuslandsUeberweisung u = transfer(id);
    if (u.ausgefuehrt())
      throw new IllegalArgumentException("Die Überweisung " + id + " wurde bereits ausgeführt und kann nicht gelöscht werden");
    Jobs.Job j = Jobs.current();
    if (j != null && !j.finished() && id.trim().equals(j.transferId))
      throw new IllegalStateException("Die Überweisung wird gerade ausgeführt");
    Map<String, Object> m = toMap(u);
    u.delete();
    m.put("geloescht", true);
    return m;
  }

  /** Nur für Tests (dev.tools=true): legt ein Offline-Konto an. */
  static Map<String, Object> createOfflineAccount(String name, String iban, String bic) throws Exception
  {
    Konto k = (Konto) Settings.getDBService().createObject(Konto.class, null);
    k.setName(name);
    k.setBezeichnung("Testkonto");
    k.setIban(iban);
    k.setBic(bic);
    k.setKontonummer(iban.substring(12));
    k.setBLZ(iban.substring(4, 12));
    k.setKundennummer("1");
    k.setWaehrung("EUR");
    k.setFlags(Konto.FLAG_OFFLINE);
    k.store();
    return toMap(k);
  }
}

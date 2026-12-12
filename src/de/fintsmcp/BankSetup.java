package de.fintsmcp;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.kapott.hbci.callback.HBCICallback;
import org.kapott.hbci.manager.BankInfo;
import org.kapott.hbci.manager.HBCIUtils;

import de.willuhn.jameica.hbci.gui.action.KontoMerge;
import de.willuhn.jameica.hbci.passports.pintan.PinTanConfigFactory;
import de.willuhn.jameica.hbci.passports.pintan.rmi.PinTanConfig;
import de.willuhn.jameica.hbci.passports.pintan.server.PassportHandleImpl;
import de.willuhn.jameica.hbci.rmi.Konto;
import de.willuhn.jameica.system.OperationCanceledException;
import de.willuhn.logging.Logger;
import de.willuhn.util.ProgressMonitor;

/**
 * Richtet einen neuen PIN/TAN-Bank-Zugang ein und legt die Konten an, die die
 * Bank dazu meldet - derselbe Ablauf wie in der Hibiscus-Oberfläche. Schlägt
 * die erste Anmeldung fehl, wird der Zugang wieder entfernt.
 */
final class BankSetup extends Jobs.Job
{
  private final BankInfo bank;
  private final String bezeichnung;
  private volatile String userId;
  private volatile String customerId;

  private volatile int status = ProgressMonitor.STATUS_RUNNING;
  private volatile boolean cancelled;
  private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
  private volatile String passport;
  private volatile List<Map<String, Object>> konten;

  private BankSetup(BankInfo bank, String userId, String customerId, String bezeichnung)
  {
    super("add_bank_access", null, null, 0);
    this.bank = bank;
    this.userId = userId;
    this.customerId = customerId;
    this.bezeichnung = bezeichnung != null ? bezeichnung : bank.getName();
  }

  static Jobs.Job start(String blz, String userId, String customerId, String bezeichnung) throws Exception
  {
    blz = blz != null ? blz.replaceAll("\\s", "") : "";
    if (!blz.matches("\\d{8}"))
      throw new IllegalArgumentException("blz muss aus 8 Ziffern bestehen (Stellen 5 bis 12 der IBAN)");

    // Die Adresse kommt ausschließlich aus der Bankenliste von HBCI4Java. An sie
    // wird die PIN gesendet - sie darf deshalb kein Parameter des Tools sein.
    BankInfo bank = HBCIUtils.getBankInfo(blz);
    if (bank == null)
      throw new IllegalArgumentException("Die BLZ " + blz + " ist nicht in der Bankenliste von Hibiscus");
    if (trim(bank.getPinTanAddress()) == null)
      throw new IllegalArgumentException("Für " + bank.getName() + " (BLZ " + blz + ") ist keine FinTS-Adresse hinterlegt - "
          + "bitte den Zugang in der Hibiscus-Oberfläche anlegen");

    // Bei mehreren Zugängen mit derselben BLZ fragt Hibiscus per Dialog nach, welcher
    // gemeint ist. Das geht im Server nicht und beträfe auch die schon vorhandenen Konten.
    for (Map<String, Object> p : Bank.passports())
    {
      if (blz.equals(p.get("blz")))
        throw new IllegalStateException("Für die BLZ " + blz + " gibt es schon einen Bank-Zugang (" + p.get("passport") + "). "
            + "Weitere Zugänge bei derselben Bank bitte in der Hibiscus-Oberfläche anlegen und dort den Konten fest zuordnen.");
    }

    BankSetup job = new BankSetup(bank, trim(userId), trim(customerId), trim(bezeichnung));
    Jobs.start(job);
    Thread t = new Thread(job::run, "fints-mcp-setup");
    t.setDaemon(true);
    t.start();
    return job;
  }

  private static String trim(String s)
  {
    return s == null || s.trim().isEmpty() ? null : s.trim();
  }

  /** Beantwortet die Fragen von HBCI4Java beim Anlegen des Passports; null = Vorgabe übernehmen. */
  String answer(int reason)
  {
    switch (reason)
    {
      case HBCICallback.NEED_COUNTRY:    return "DE";
      case HBCICallback.NEED_BLZ:        return this.bank.getBlz();
      case HBCICallback.NEED_HOST:       return this.bank.getPinTanAddress();
      case HBCICallback.NEED_PORT:       return "443";
      case HBCICallback.NEED_FILTER:     return "Base64";
      case HBCICallback.NEED_USERID:     return this.userId;
      case HBCICallback.NEED_CUSTOMERID: return this.customerId;
      default:                           return null;
    }
  }

  private void run()
  {
    PinTanConfig config = null;
    boolean ok = false;
    try
    {
      if (this.userId == null)
      {
        this.userId = trim(Prompts.ask(new Prompts.Prompt("login",
            "Benutzerkennung (Anmeldename bzw. Legitimations-ID) für das Online-Banking bei " + this.bank.getName())));
        if (this.userId == null)
          throw new OperationCanceledException("Keine Benutzerkennung angegeben");
      }
      if (this.customerId == null)
        this.customerId = this.userId;
      checkCancelled();

      config = PinTanConfigFactory.create();
      config.setHBCIVersion("300");
      config.setBezeichnung(this.bezeichnung);
      // Schon jetzt speichern: `fints-mcp pin` findet nur gespeicherte Zugänge
      PinTanConfigFactory.store(config);
      this.passport = new File(config.getFilename()).getName();
      checkCancelled();

      Konto[] found = new PassportHandleImpl(config).getKonten();
      checkCancelled();
      if (found == null || found.length == 0)
        throw new IllegalStateException("Die Bank hat zu diesem Zugang keine Konten gemeldet");

      Set<Object> before = new HashSet<>();
      for (Map<String, Object> k : Bank.accounts())
        before.add(k.get("konto_id"));
      new KontoMerge().handleAction(found);
      List<Map<String, Object>> added = Bank.accounts();
      added.removeIf(k -> before.contains(k.get("konto_id")));
      this.konten = added;
      if (added.size() < found.length)
        this.errors.add("Die Bank meldet " + found.length + " Konten, neu angelegt wurden " + added.size()
            + " (die übrigen gab es schon oder sie ließen sich nicht speichern - siehe `fints-mcp logs`)");
      ok = true;
    }
    catch (Throwable t)
    {
      if (this.cancelled || isCancel(t))
      {
        this.cancelled = true;
        Logger.warn("fints-mcp: bank setup cancelled: " + t.getMessage());
      }
      else
        Logger.error("fints-mcp: bank setup failed", t);
      this.errors.add(isCancel(t) || !this.cancelled ? message(t) : "Abgebrochen");
    }
    finally
    {
      if (!ok && config != null)
        rollback(config);
      this.status = ok ? ProgressMonitor.STATUS_DONE : this.cancelled ? ProgressMonitor.STATUS_CANCEL : ProgressMonitor.STATUS_ERROR;
    }
  }

  private void rollback(PinTanConfig config)
  {
    try
    {
      String file = new File(config.getFilename()).getName();
      PinTanConfigFactory.delete(config);
      Pins.invalidate(file);
      this.passport = null;
    }
    catch (Exception e)
    {
      Logger.error("fints-mcp: unable to remove incomplete bank access", e);
      this.errors.add("Der unvollständige Bank-Zugang konnte nicht entfernt werden: " + e.getMessage());
    }
  }

  private void checkCancelled()
  {
    if (this.cancelled)
      throw new OperationCanceledException("Abgebrochen");
  }

  private static boolean isCancel(Throwable t)
  {
    for (; t != null; t = t.getCause())
      if (t instanceof OperationCanceledException)
        return true;
    return false;
  }

  /** Die innerste Meldung ist die aussagekräftige, außen steht nur "error while opening passport". */
  private static String message(Throwable t)
  {
    String msg = t.toString();
    for (; t != null; t = t.getCause())
      if (trim(t.getMessage()) != null)
        msg = t.getMessage();
    return msg;
  }

  @Override boolean finished()        { return this.status != ProgressMonitor.STATUS_RUNNING; }
  @Override int status()              { return this.status; }
  @Override boolean cancelled()       { return this.cancelled; }
  @Override void cancel()             { this.cancelled = true; }
  @Override List<String> warnings()   { return Collections.emptyList(); }
  @Override List<String> errors()
  {
    synchronized (this.errors)
    {
      return new ArrayList<>(this.errors);
    }
  }

  @Override
  Map<String, Object> toMap()
  {
    Map<String, Object> m = new LinkedHashMap<>(super.toMap());
    m.put("bank", this.bank.getName());
    m.put("blz", this.bank.getBlz());
    m.put("url", this.bank.getPinTanAddress());
    if (this.passport != null) m.put("passport", this.passport);
    if (this.konten != null) m.put("neue_konten", this.konten);
    if (finished() && this.konten == null)
      m.put("hinweis", "Es wurde kein Bank-Zugang eingerichtet." + (this.cancelled ? "" : " Nach einer abgelehnten PIN "
          + "nicht wiederholt probieren - die Bank sperrt den Zugang nach wenigen Fehlversuchen."));
    return m;
  }
}

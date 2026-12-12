package de.fintsmcp;

import java.io.File;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Resource;

import org.kapott.hbci.GV_Result.GVRVoP.VoPResult;
import org.kapott.hbci.GV_Result.GVRVoP.VoPResultItem;
import org.kapott.hbci.GV_Result.GVRVoP.VoPStatus;
import org.kapott.hbci.exceptions.HBCI_Exception;
import org.kapott.hbci.manager.HBCIUtils;
import org.kapott.hbci.manager.MatrixCode;
import org.kapott.hbci.manager.QRCode;
import org.kapott.hbci.passport.AbstractHBCIPassport;
import org.kapott.hbci.passport.AbstractPinTanPassport;
import org.kapott.hbci.passport.HBCIPassport;
import org.kapott.hbci.passport.HBCIPassportPinTan;

import de.willuhn.annotation.Lifecycle;
import de.willuhn.annotation.Lifecycle.Type;
import de.willuhn.jameica.hbci.AbstractHibiscusHBCICallback;
import de.willuhn.jameica.hbci.Settings;
import de.willuhn.jameica.hbci.passport.PassportHandle;
import de.willuhn.jameica.hbci.passports.pintan.PtSecMech;
import de.willuhn.jameica.hbci.passports.pintan.rmi.PinTanConfig;
import de.willuhn.jameica.hbci.rmi.Konto;
import de.willuhn.jameica.hbci.rmi.Nachricht;
import de.willuhn.jameica.hbci.synchronize.SynchronizeSession;
import de.willuhn.jameica.hbci.synchronize.hbci.HBCISynchronizeBackend;
import de.willuhn.jameica.security.Wallet;
import de.willuhn.jameica.system.OperationCanceledException;
import de.willuhn.logging.Logger;
import de.willuhn.util.Base64;

/**
 * HBCI-Callback für den Server-Betrieb. Entspricht in der Logik dem
 * GUI-Callback von Hibiscus, stellt Rückfragen aber über {@link Prompts}
 * an den MCP-Client statt über Dialoge.
 */
@Lifecycle(Type.CONTEXT)
public class McpCallback extends AbstractHibiscusHBCICallback
{
  @Resource private HBCISynchronizeBackend backend = null;

  /** Für die Laufzeit des Servers gemerkte Auswahl (TAN-Verfahren, TAN-Medium) je Bank-Zugang. */
  private final Map<String, String> choices = new ConcurrentHashMap<>();

  @Override
  public void log(String msg, int level, Date date, StackTraceElement trace)
  {
    switch (level)
    {
      case HBCIUtils.LOG_INTERN:
      case HBCIUtils.LOG_DEBUG2:
        Logger.trace(msg);
        break;
      case HBCIUtils.LOG_DEBUG:
        Logger.debug(msg);
        break;
      case HBCIUtils.LOG_INFO:
        Logger.info(msg);
        break;
      case HBCIUtils.LOG_WARN:
        if (msg != null && (msg.startsWith("konnte folgenden nutzerdefinierten Wert nicht in Nachricht einsetzen:")
            || msg.startsWith("could not insert the following user-defined data")
            || msg.matches(".*Algorithmus .* nicht implementiert")))
        {
          Logger.debug(msg);
          break;
        }
        Logger.warn(msg);
        Jobs.log("[Hinweis] " + msg);
        break;
      case HBCIUtils.LOG_ERR:
        SynchronizeSession session = this.backend.getCurrentSession();
        if (session != null && msg != null)
          session.getErrors().add(msg.replace("HBCI error code: ", ""));
        Logger.error(msg + " " + trace);
        Jobs.log("[Fehler] " + msg);
        break;
      default:
        Logger.warn(msg);
    }
  }

  @Override
  protected void status(String text)
  {
    Logger.info(text);
  }

  @Override
  public void callback(HBCIPassport passport, int reason, String msg, int datatype, StringBuffer retData)
  {
    final SynchronizeSession session = this.backend.getCurrentSession();
    try
    {
      switch (reason)
      {
        case NEED_PASSPHRASE_LOAD:
        case NEED_PASSPHRASE_SAVE:
        {
          // Identisch zur GUI: der Schlüssel der Passport-Datei liegt im Hibiscus-Wallet
          Wallet w = Settings.getWallet();
          String key = "hbci.passport.password." + passport.getClass().getName();
          String pw = (String) w.get(key);
          if (pw == null || pw.isEmpty())
          {
            byte[] pass = new byte[8];
            SecureRandom.getInstance("SHA1PRNG").nextBytes(pass);
            pw = Base64.encode(pass);
            w.set(key, pw);
          }
          set(retData, pw);
          return;
        }

        case NEED_PT_PIN:
        {
          String file = file(passport);
          String pin = Pins.get(file);
          if (pin == null)
          {
            Prompts.Prompt p = prompt(passport, session, "pin", "PIN für den Bank-Zugang " + label(passport) + " benötigt");
            pin = Prompts.ask(p);
            if (pin == null || pin.isEmpty())
              throw new OperationCanceledException("Keine PIN eingegeben");
          }
          set(retData, pin);
          return;
        }

        case WRONG_PIN:
          Logger.error("detected wrong PIN: " + msg);
          Jobs.log("[Fehler] Die Bank hat die PIN abgelehnt. Sie wurde verworfen und muss neu eingegeben werden.");
          Pins.invalidate(file(passport));
          return;

        case NEED_PT_SECMECH:
        {
          String list = retData.toString();
          ((AbstractHBCIPassport) passport).setPersistentData(PassportHandle.CONTEXT_SECMECHLIST, list);
          PinTanConfig config = config(passport);
          PtSecMech stored = config != null ? config.getStoredSecMech() : null;
          String id = stored != null ? stored.getId() : null;
          if (id == null || PtSecMech.contains(list, id) == null)
            id = this.choices.get("secmech." + file(passport));
          if (id == null || PtSecMech.contains(list, id) == null)
          {
            List<String> options = Arrays.asList(list.split("\\|"));
            if (options.size() == 1)
              id = options.get(0).split(":")[0];
            else
            {
              Prompts.Prompt p = prompt(passport, session, "choice", "Bitte TAN-Verfahren wählen");
              p.options = options;
              id = Prompts.ask(p);
              if (id == null || PtSecMech.contains(list, id.trim()) == null)
                throw new OperationCanceledException("Kein gültiges TAN-Verfahren gewählt");
              id = id.trim();
              this.choices.put("secmech." + file(passport), id);
            }
          }
          Logger.info("using tan sec mech " + id);
          set(retData, id);
          return;
        }

        case NEED_PT_TANMEDIA:
        {
          String list = retData.toString();
          ((AbstractHBCIPassport) passport).setPersistentData(PassportHandle.CONTEXT_TANMEDIALIST, list);
          if (list.length() > 0 && !list.contains("|"))
            return; // genau ein Medium von der Bank vorgegeben
          PinTanConfig config = config(passport);
          String media = config != null ? config.getTanMedia() : null;
          if (media == null || media.isEmpty())
            media = this.choices.get("tanmedia." + file(passport));
          if (media == null || media.isEmpty())
          {
            Prompts.Prompt p = prompt(passport, session, "choice", "Bitte TAN-Medium (Bezeichnung des Geräts) angeben");
            if (list.length() > 0)
              p.options = Arrays.asList(list.split("\\|"));
            media = Prompts.ask(p);
            if (media == null || media.trim().isEmpty())
              throw new OperationCanceledException("Kein TAN-Medium angegeben");
            media = media.trim();
            this.choices.put("tanmedia." + file(passport), media);
          }
          set(retData, media);
          return;
        }

        case NEED_PT_PHOTOTAN:
        {
          Prompts.Prompt p = prompt(passport, session, "phototan", msg);
          MatrixCode code = MatrixCode.tryParse(retData.toString());
          if (code != null)
          {
            p.image = code.getImage();
            p.mime = code.getMimetype();
          }
          set(retData, tan(p, session));
          return;
        }

        case NEED_PT_QRTAN:
        {
          QRCode code = QRCode.tryParse(retData.toString(), msg);
          Prompts.Prompt p = prompt(passport, session, "qrtan", code != null && code.getMessage() != null ? code.getMessage() : msg);
          if (code != null)
          {
            p.image = code.getImage();
            p.mime = code.getMimetype();
          }
          set(retData, tan(p, session));
          return;
        }

        case NEED_PT_TAN:
        {
          String flicker = retData.toString();
          Prompts.Prompt p = prompt(passport, session, flicker.isEmpty() ? "tan" : "chiptan", msg);
          if (!flicker.isEmpty())
            p.payload = flicker;
          set(retData, tan(p, session));
          return;
        }

        case NEED_PT_DECOUPLED:
          // Freigabe in der Banking-App. HBCI4Java fragt den Status anschließend
          // selbst in den von der Bank vorgegebenen Abständen ab.
          Jobs.notice("Bitte den Auftrag jetzt in der Banking-App freigeben: " + msg);
          if (passport instanceof AbstractPinTanPassport)
          {
            // Die Bank gibt vor, wie lange vor der ersten Statusabfrage zu warten ist
            Integer wait = ((AbstractPinTanPassport) passport).getMinimumTimeBeforeFirstDecoupledRefresh();
            Thread.sleep(Math.min(Math.max(wait != null ? wait : 5, 2), 60) * 1000L);
          }
          return;

        case NEED_PT_DECOUPLED_RETRY:
          Jobs.notice("Warte weiter auf die Freigabe in der Banking-App");
          if (Jobs.current() != null && Jobs.current().cancelled())
            throw new OperationCanceledException("Abgebrochen");
          return;

        case HAVE_VOP_RESULT:
        {
          VoPResult result = (VoPResult) ((AbstractHBCIPassport) passport).getPersistentData(AbstractHBCIPassport.KEY_VOP_RESULT);
          StringBuilder sb = new StringBuilder("Empfängerprüfung (Verification of Payee): ");
          sb.append(msg != null ? msg : "");
          boolean allMatch = result != null && result.getItems() != null && !result.getItems().isEmpty();
          if (result != null)
          {
            if (result.getText() != null)
              sb.append("\n").append(result.getText());
            if (result.getItems() != null)
            {
              for (VoPResultItem i : result.getItems())
              {
                allMatch &= i.getStatus() == VoPStatus.MATCH;
                sb.append("\n- Status: ").append(i.getStatus() != null ? i.getStatus().getDescription() : "unbekannt");
                sb.append(", angegebener Name: ").append(i.getOriginal());
                if (i.getName() != null) sb.append(", Name laut Bank: ").append(i.getName());
                if (i.getIban() != null) sb.append(", IBAN: ").append(i.getIban());
                if (i.getAmount() != null) sb.append(", Betrag: ").append(i.getAmount());
                if (i.getText() != null) sb.append(", Hinweis: ").append(i.getText());
              }
            }
          }
          if (allMatch)
          {
            Jobs.log("Empfängerprüfung: Name stimmt überein");
            set(retData, "true");
            return;
          }
          String answer = Prompts.ask(prompt(passport, session, "vop", sb.toString()));
          boolean ok = "true".equalsIgnoreCase(answer);
          Jobs.log("Empfängerprüfung: " + (ok ? "vom Nutzer bestätigt" : "abgelehnt - Auftrag wird nicht ausgeführt"));
          set(retData, Boolean.toString(ok));
          return;
        }

        case HAVE_INST_MSG:
          try
          {
            Nachricht n = (Nachricht) Settings.getDBService().createObject(Nachricht.class, null);
            n.setBLZ(passport.getBLZ());
            n.setNachricht(msg);
            n.setDatum(new Date());
            n.store();
          }
          catch (Exception e)
          {
            Logger.error("unable to store system message", e);
          }
          return;

        case USERID_CHANGED:
          ((AbstractHBCIPassport) passport).setPersistentData(PassportHandle.CONTEXT_USERID_CHANGED, retData.toString());
          return;

        case HAVE_IBAN_ERROR:
        case HAVE_CRC_ERROR:
          Logger.error("IBAN/CRC error: " + msg + " [" + retData + "]");
          return;

        case NEED_CONNECTION:
        case CLOSE_CONNECTION:
          return;

        case NEED_COUNTRY:
        case NEED_BLZ:
        case NEED_HOST:
        case NEED_PORT:
        case NEED_FILTER:
        case NEED_USERID:
        case NEED_CUSTOMERID:
        {
          // Nur beim Anlegen eines neuen Bank-Zugangs
          Jobs.Job job = Jobs.current();
          String value = job instanceof BankSetup && !job.finished() ? ((BankSetup) job).answer(reason) : null;
          if (value == null)
            throw new HBCI_Exception("Angabe zum Bank-Zugang fehlt: " + msg);
          set(retData, value);
          return;
        }

        default:
          // Schlüsselwechsel, Chipkarten: das bleibt der GUI vorbehalten
          Logger.error("unsupported callback reason " + reason + ": " + msg);
          throw new HBCI_Exception("Rückfrage der Bank wird im MCP-Server nicht unterstützt (Grund " + reason + "): " + msg
              + " - bitte einmal in der Hibiscus-Oberfläche erledigen");
      }
    }
    catch (OperationCanceledException oce)
    {
      if (session != null)
        session.cancel();
      else if (Jobs.current() instanceof BankSetup)
        Jobs.current().cancel(); // HBCI4Java reicht die Ursache nicht immer durch
      throw oce;
    }
    catch (RuntimeException re)
    {
      throw re;
    }
    catch (Exception e)
    {
      throw new HBCI_Exception(e);
    }
  }

  private String tan(Prompts.Prompt p, SynchronizeSession session)
  {
    String tan = Prompts.ask(p);
    if (tan == null || tan.trim().isEmpty())
      throw new OperationCanceledException("Keine TAN eingegeben");
    return tan.trim();
  }

  private Prompts.Prompt prompt(HBCIPassport passport, SynchronizeSession session, String type, String text)
  {
    Prompts.Prompt p = new Prompts.Prompt(type, text);
    p.passport = file(passport);
    try
    {
      Konto k = session != null ? session.getKonto() : null;
      if (k != null)
        p.konto = k.getLongName();
    }
    catch (Exception e)
    {
      Logger.error("unable to determine account", e);
    }
    return p;
  }

  private static void set(StringBuffer retData, String value)
  {
    retData.replace(0, retData.length(), value);
  }

  /** Dateiname der Passport-Datei - identifiziert den Bank-Zugang. */
  static String file(HBCIPassport passport)
  {
    if (passport instanceof HBCIPassportPinTan)
    {
      String f = ((HBCIPassportPinTan) passport).getFileName();
      if (f != null)
        return new File(f).getName();
    }
    return passport.getClass().getSimpleName();
  }

  private static PinTanConfig config(HBCIPassport passport)
  {
    Object o = ((AbstractHBCIPassport) passport).getPersistentData(PassportHandle.CONTEXT_CONFIG);
    return o instanceof PinTanConfig ? (PinTanConfig) o : null;
  }

  private static String label(HBCIPassport passport)
  {
    List<String> parts = new ArrayList<>();
    try
    {
      PinTanConfig c = config(passport);
      if (c != null && c.getBezeichnung() != null && !c.getBezeichnung().isEmpty())
        parts.add(c.getBezeichnung());
      parts.add("BLZ " + passport.getBLZ());
    }
    catch (Exception e)
    {
      // nur Beschriftung
    }
    parts.add(file(passport));
    return String.join(", ", parts);
  }
}

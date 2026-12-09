package de.fintsmcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import de.willuhn.jameica.hbci.synchronize.SynchronizeBackend;
import de.willuhn.jameica.hbci.synchronize.SynchronizeSession;
import de.willuhn.jameica.hbci.synchronize.jobs.SynchronizeJob;
import de.willuhn.util.ProgressMonitor;

/**
 * Verwaltet den jeweils einen laufenden Bank-Auftrag (Abruf oder Überweisung).
 * Hibiscus führt Aufträge im Hintergrund aus; hier wird ihr Zustand beobachtet.
 */
final class Jobs
{
  static final class Job
  {
    final String id = UUID.randomUUID().toString().substring(0, 8);
    final String kind;            // sync | transfer
    final String kontoId;
    final String transferId;
    final int lastUmsatzId;       // höchste Umsatz-ID vor dem Abruf
    final long started = System.currentTimeMillis();
    final LinkedList<String> log = new LinkedList<>();
    volatile String notice;
    SynchronizeSession session;
    SynchronizeBackend backend;

    Job(String kind, String kontoId, String transferId, int lastUmsatzId)
    {
      this.kind = kind;
      this.kontoId = kontoId;
      this.transferId = transferId;
      this.lastUmsatzId = lastUmsatzId;
    }

    boolean finished()
    {
      boolean gone = this.backend.getCurrentSession() != this.session;
      int s = this.session.getStatus();
      boolean terminal = s == ProgressMonitor.STATUS_DONE || s == ProgressMonitor.STATUS_ERROR || s == ProgressMonitor.STATUS_CANCEL;
      // Der Status wird gesetzt, bevor der Hintergrund-Thread aufgeräumt hat
      return gone && (terminal || System.currentTimeMillis() - this.started > 3000);
    }

    String state()
    {
      if (!finished())
        return Prompts.current() != null ? "waiting_for_user" : "running";
      switch (this.session.getStatus())
      {
        case ProgressMonitor.STATUS_DONE:   return this.session.getErrors().isEmpty() ? "done" : "done_with_errors";
        case ProgressMonitor.STATUS_CANCEL: return "cancelled";
        default:                            return "error";
      }
    }

    Map<String, Object> toMap()
    {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("job_id", id);
      m.put("kind", kind);
      m.put("konto_id", kontoId);
      if (transferId != null) m.put("transfer_id", transferId);
      String state = state();
      m.put("state", state);
      Prompts.Prompt p = Prompts.current();
      if (p != null && !finished())
        m.put("prompt", p.toMap());
      else if (notice != null && state.equals("running"))
        m.put("notice", notice);
      if (!session.getErrors().isEmpty()) m.put("errors", new ArrayList<>(session.getErrors()));
      if (!session.getWarnings().isEmpty()) m.put("warnings", new ArrayList<>(session.getWarnings()));
      synchronized (log)
      {
        if (!log.isEmpty()) m.put("log", new ArrayList<>(log));
      }
      return m;
    }
  }

  private static volatile Job current;

  private Jobs() {}

  static Job current()
  {
    return current;
  }

  static boolean busy()
  {
    Job j = current;
    return j != null && !j.finished();
  }

  /** Startet den Auftrag. Es läuft immer nur einer gleichzeitig. */
  static synchronized Job start(Job job, SynchronizeBackend backend, List<SynchronizeJob> jobs) throws Exception
  {
    if (busy())
      throw new IllegalStateException("Es läuft bereits ein Auftrag (job_id " + current.id + "). Erst get_status abwarten oder cancel_job aufrufen.");
    job.backend = backend;
    job.session = backend.execute(jobs);
    current = job;
    return job;
  }

  /** Wartet, bis der Auftrag fertig ist, eine Rückfrage ansteht oder die Zeit abläuft. */
  static void await(Job job, int seconds) throws InterruptedException
  {
    long end = System.currentTimeMillis() + seconds * 1000L;
    while (System.currentTimeMillis() < end)
    {
      if (job.finished() || Prompts.current() != null)
        return;
      Thread.sleep(200);
    }
  }

  static void log(String text)
  {
    Job j = current;
    if (j == null || text == null)
      return;
    synchronized (j.log)
    {
      j.log.add(text);
      while (j.log.size() > 40)
        j.log.removeFirst();
    }
  }

  static void notice(String text)
  {
    Job j = current;
    if (j != null)
      j.notice = text;
  }
}

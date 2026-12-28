package covia.adapter.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import covia.grid.Job;
import covia.venue.Cancellation;
import covia.venue.JobManager;

/**
 * The operation a tool call runs, from before its job exists, so that a stop at
 * any point ends it (AGENT_LOOP.md §2.5.2).
 */
final class RunningOperation {

	private static final Logger log = LoggerFactory.getLogger(RunningOperation.class);

	private Job job;
	private JobManager jobs;
	private Cancellation.Stop stopped;

	/** The call's job exists; its adapter has not started. */
	void started(Job started, JobManager manager) {
		Cancellation.Stop stop;
		synchronized (this) {
			job = started;
			jobs = manager;
			stop = stopped;
		}
		if (stop != null) end(started, manager, stop);
	}

	synchronized Job job() { return job; }

	/** The stop that ended the call, or null. */
	synchronized Cancellation.Stop stopped() { return stopped; }

	/** Ends the call. Returns false when it has already finished or been stopped. */
	boolean stop(Cancellation.Stop stop) {
		Job running;
		JobManager manager;
		synchronized (this) {
			if (stopped != null || (job != null && job.isFinished())) return false;
			stopped = stop;
			running = job;
			manager = jobs;
		}
		if (running != null) end(running, manager, stop);
		return true;
	}

	/**
	 * Cancels the call's job. A call stopped alone is recorded first when it is
	 * not yet, as one that outlasts its time limit is, so whoever stopped it
	 * finds it cancelled and why.
	 */
	private static void end(Job running, JobManager manager, Cancellation.Stop stop) {
		Job recorded = running;
		if (stop.callOnly()) {
			try {
				recorded = manager.mirror(running);
			} catch (RuntimeException e) {
				log.warn("Stopped tool call {} not recorded: {}", running.getID(), e.toString());
			}
		}
		recorded.cancel(stop.reason());
	}
}

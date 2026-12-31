package covia.venue;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Strings;
import covia.adapter.token.AccessToken;
import covia.api.Fields;
import covia.api.Abilities;
import covia.grid.Attribution;

/** Shared resource checks for Job APIs and scheduled events. */
public class AccessControl {

	private final Engine engine;

	AccessControl(Engine engine) {
		this.engine = engine;
	}

	/** Whether the caller may read the Job whose record {@code jobData} is kept in {@code account}. */
	public boolean canAccessJob(RequestContext ctx, AString account, AMap<AString, ACell> jobData) {
		return canAccessJob(ctx, account, jobData, Abilities.JOB_READ);
	}

	/**
	 * Job abilities are independent of raw lattice CRUD. The account a job is
	 * kept in supplies ordinary standing, but never bypasses a scope or access
	 * token. Being the record's caller is not a grant. Other principals need a
	 * valid delegation.
	 *
	 * <p>There are two exceptions, as asking is of no use without the answer. A
	 * token reads, follows, continues and cancels its own asks of an agent while
	 * it may still ask that agent ({@link #followsItsAsk}). And an anonymous
	 * caller's job is read by its id ({@link #isAnonymousRead}).</p>
	 *
	 * @param account the account the job's record is kept in
	 */
	public boolean canAccessJob(RequestContext ctx, AString account, AMap<AString, ACell> jobData, AString ability) {
		if (hasJobAuthority(ctx, account, jobData, ability)) return true;
		if (!followsItsAsk(ctx, account, jobData, ability) && !isAnonymousRead(ctx, account, jobData, ability)) return false;
		// No grant covers either with this ability, so the rules on the job are asked here
		return jobData.get(Fields.ID) instanceof Blob id
			&& engine.ruleDenial(ctx, JobManager.resource(account, id), ability, null) == null;
	}

	/**
	 * Whether this is a read of a job in the account that anonymous callers
	 * share, by a request that may read the account's data. Nothing but its
	 * unguessable id tells one anonymous caller's job from another's, so
	 * whoever names it reads it; listing the jobs still needs
	 * {@link Abilities#JOB_READ}. The operator's public scope decides, as for
	 * all else in that account.
	 */
	private boolean isAnonymousRead(RequestContext ctx, AString account, AMap<AString, ACell> jobData, AString ability) {
		return Abilities.JOB_READ.equals(ability) && engine.isPublicPrincipal(account)
			&& hasJobAuthority(ctx, account, jobData, Capability.CRUD_READ);
	}

	/**
	 * Whether the caller may delete the Job: only with
	 * {@link Abilities#JOB_MANAGE} over it, since the record is its account's
	 * to keep, whoever's ask it was.
	 */
	boolean canDeleteJob(RequestContext ctx, AString account, AMap<AString, ACell> jobData) {
		return hasJobAuthority(ctx, account, jobData, Abilities.JOB_MANAGE);
	}

	private boolean hasJobAuthority(RequestContext ctx, AString account, AMap<AString, ACell> jobData, AString ability) {
		if (ctx == null || jobData == null) return false;
		AString owner = account;
		if (owner == null || ctx.getUserDID() == null) return false;
		// An incomplete record has no delegable resource; only its unscoped owner.
		if (!(jobData.get(Fields.ID) instanceof Blob id))
			return owner.equals(ctx.getUserDID()) && isOwnerOutright(ctx) && !ctx.isNarrowed();
		return reaches(ctx, owner, JobManager.resource(owner, id), ability, Strings.create(engine.config().getBaseUrl()));
	}

	/**
	 * {@code record}, a job's, as that of a request {@code ctx} makes of the
	 * agent at {@code address}: the agent, the session, and the access token
	 * the request came through, if one did ({@link AccessToken#mark}). Every
	 * job that asks an agent is recorded so, its agent and token in one update.
	 */
	public static AMap<AString, ACell> recordAsk(AMap<AString, ACell> record, RequestContext ctx,
			AString agentId, AString address, Blob sessionId) {
		AMap<AString, ACell> asked = record.assoc(Fields.AGENT_ID, agentId)
			.assoc(Fields.ADDRESS, address).assoc(Fields.SESSION_ID, sessionId);
		AMap<AString, ACell> token = tokenOf(ctx);
		return (token == null) ? asked : asked.assoc(Fields.ASKED_WITH, token);
	}

	/**
	 * Whether {@code record} is of something the request's access token asked
	 * of an agent: it was asked through that token, and by the principal the
	 * request acts as, so not by an agent the token set to work.
	 *
	 * @param account the account the record is kept in
	 */
	public static boolean askedIt(RequestContext ctx, AString account, AMap<AString, ACell> record) {
		AMap<AString, ACell> token = tokenOf(ctx);
		return token != null && token.equals(record.get(Fields.ASKED_WITH))
			&& ctx.getAuthorityDID().equals(Attribution.caller(record, account));
	}

	/** The access token {@code ctx} came through, as a record names it; null for none, or within a callable's call. */
	private static AMap<AString, ACell> tokenOf(RequestContext ctx) {
		AMap<AString, ACell> token = (ctx.getCallable() != null) ? null : Engine.presentedToken(ctx);
		return (token == null) ? null : AccessToken.mark(token);
	}

	/**
	 * Whether the job is the request's token's own ask ({@link #askedIt}) and
	 * the token may still ask that agent, there or in that session: to send it
	 * more needs {@link Abilities#AGENT_MESSAGE}, anything else
	 * {@link Abilities#AGENT_REQUEST}. So emptying a token's caps ends its
	 * access to what it asked before.
	 */
	private boolean followsItsAsk(RequestContext ctx, AString account, AMap<AString, ACell> jobData, AString ability) {
		if (ctx == null || jobData == null || !askedIt(ctx, account, jobData)) return false;
		if (!(jobData.get(Fields.ADDRESS) instanceof AString address)) return false;
		AString talk = Abilities.JOB_MESSAGE.equals(ability) ? Abilities.AGENT_MESSAGE : Abilities.AGENT_REQUEST;
		if (engine.authorityCovers(ctx, address, talk)) return true;
		Blob session = Ids.stored(jobData.get(Fields.SESSION_ID));
		return session != null && engine.authorityCovers(ctx, Engine.sessionResource(address, session), talk);
	}

	/**
	 * Whether the request may use {@code ability} on the scheduled event at
	 * {@code resource} ({@code <account>/x/schedule/<id>}) in {@code account}:
	 * {@code crud/read} inspects and lists it, {@link Abilities#SCHEDULE_MANAGE}
	 * cancels or triggers it. Having scheduled an event grants nothing, as
	 * having started a job does not.
	 */
	public boolean canAccessEvent(RequestContext ctx, AString account, AString resource, AString ability) {
		if (ctx == null || account == null || ctx.getUserDID() == null) return false;
		return reaches(ctx, account, resource, ability, null);
	}

	/**
	 * Whether the request's authority covers {@code ability} on {@code resource}
	 * in {@code account}, as for any resource: an account's whole authority
	 * covers what it holds, the caps of a token, callable or agent decide within
	 * it, and another account's resource needs a grant.
	 */
	private boolean reaches(RequestContext ctx, AString account, AString resource, AString ability, AString destination) {
		RequestContext authority = engine.authorityFrame(ctx);
		if (!account.equals(authority.getUserDID()) && !account.equals(authority.getAuthorityDID())
				&& !engine.crossUserAllows(ctx, resource, ability, destination)) return false;
		return engine.authorityCovers(ctx, resource, ability, destination);
	}

	/**
	 * Whether the request acts with its namespace owner's whole authority: the
	 * authority it acts with ({@link Engine#authorityFrame}) is that owner's,
	 * unscoped. An agent whose authority comes from another account is never
	 * its owner outright.
	 */
	private boolean isOwnerOutright(RequestContext ctx) {
		RequestContext authority = engine.authorityFrame(ctx);
		return authority.getCaps() == null && ctx.getUserDID().equals(authority.getUserDID());
	}

}

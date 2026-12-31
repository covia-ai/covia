package covia.api;

import convex.core.data.AString;
import convex.core.data.Strings;

/**
 * Shared covia capability abilities — the {@code can} of a UCAN grant.
 *
 * <p>One home for the covia-specific ability strings so they are never
 * inline-interned or duplicated per adapter. The generic CRUD abilities
 * ({@code crud/read}, {@code crud/write}, {@code crud/delete}) live on
 * {@link convex.auth.ucan.Capability}; these are the covia-domain additions on
 * top.</p>
 */
public final class Abilities {

	private Abilities() {}

	/** Look up an operation by reference and start its Job. {@code with}
	 *  names the permitted location or operation tree, whoever publishes it.
	 *  This grants no authority over resources the operation uses. A directly
	 *  bound tool needs its action authority, not arbitrary lookup permission. */
	public static final AString INVOKE        = Strings.intern("invoke");

	/** Read a Job's public record, result and updates. */
	public static final AString JOB_READ      = Strings.intern("job/read");
	/** Control a Job's lifecycle, including deleting its retained record. */
	public static final AString JOB_MANAGE    = Strings.intern("job/manage");
	/** Deliver input to an existing Job; grants no execution authority. */
	public static final AString JOB_MESSAGE   = Strings.intern("job/message");

	public static final AString ASSET_READ    = Strings.intern("asset/read");
	public static final AString ASSET_STORE   = Strings.intern("asset/store");
	public static final AString SECRET_WRITE  = Strings.intern("secret/write");
	/** Use a secret's value in an operation without seeing it. A grant of it
	 *  may be bound to a destination url prefix ({@code nb.url}). */
	public static final AString SECRET_USE    = Strings.intern("secret/use");
	/** Reveal plaintext to its owner through a direct, non-recorded call. */
	public static final AString SECRET_EXTRACT = Strings.intern("secret/extract");
	/** Send a connected account's access token in a request without seeing it
	 *  ({@code <did>/x/oauth/<provider>}). A grant of it may be bound to a
	 *  destination url prefix ({@code nb.url}). */
	public static final AString OAUTH_USE     = Strings.intern("oauth/use");
	/** Connect an account at a provider: whoever approves the returned URL
	 *  becomes the connection ({@code <did>/x/oauth/<provider>}). */
	public static final AString OAUTH_CONNECT = Strings.intern("oauth/connect");
	/** Disconnect an account, revoking its grant at the provider
	 *  ({@code <did>/x/oauth/<provider>}). */
	public static final AString OAUTH_DISCONNECT = Strings.intern("oauth/disconnect");
	/** Every use of a held key or mnemonic ({@code <did>/x/crypto/keys/<key>},
	 *  {@code <did>/x/crypto/mnemonics/<id>}); covers each {@code key/…} ability. */
	public static final AString KEY           = Strings.intern("key");
	/** Put a key or mnemonic into a keyring, or generate or derive one there. */
	public static final AString KEY_ADD       = Strings.intern("key/add");
	/** Remove a key or mnemonic from a keyring. */
	public static final AString KEY_REMOVE    = Strings.intern("key/remove");
	/** Sign anything with a held key; covers every {@code key/sign/…}. */
	public static final AString KEY_SIGN      = Strings.intern("key/sign");
	/** Sign UCAN grants with a held key ({@code ucan:issue}). */
	public static final AString KEY_SIGN_GRANT  = Strings.intern("key/sign/grant");
	/** Sign Convex transactions with a held key ({@code convex:transact}). */
	public static final AString KEY_SIGN_CONVEX = Strings.intern("key/sign/convex");
	/** Sign content the caller chooses with a held key ({@code crypto:sign},
	 *  {@code crypto:jwt-sign}), which can produce any other kind of signature. */
	public static final AString KEY_SIGN_RAW  = Strings.intern("key/sign/raw");
	/** Decrypt with a held key ({@code crypto:decrypt}). */
	public static final AString KEY_DECRYPT   = Strings.intern("key/decrypt");
	/** Derive keys from a held mnemonic ({@code crypto:derive-key}). */
	public static final AString KEY_DERIVE    = Strings.intern("key/derive");
	public static final AString MCP_MANAGE    = Strings.intern("mcp/manage");
	/** Create, change or delete an access token accepted at MCP alone, through the
	 *  MCP token operations ({@code <did>/x/token/<name>}). */
	public static final AString MCP_TOKEN     = Strings.intern("mcp/token");
	/** Administer access tokens directly: its leaf {@code admin/token/<access point>}
	 *  covers the tokens accepted there ({@code <did>/x/token/<name>}). */
	public static final AString ADMIN_TOKEN   = Strings.intern("admin/token");
	/** Administer access tokens accepted at MCP, such as fetching a bearer again. */
	public static final AString ADMIN_TOKEN_MCP = Strings.intern("admin/token/mcp");
	/** Call a callable without passing its gate ({@code <owner>/x/callable/<name>}). */
	public static final AString CALLABLE_CALL   = Strings.intern("callable/call");
	/** Create, change or delete a callable ({@code <did>/x/callable/<name>}). */
	public static final AString CALLABLE_MANAGE = Strings.intern("callable/manage");
	/** Create, change or delete a rule ({@code <did>/x/rule/<name>}). */
	public static final AString RULE_MANAGE = Strings.intern("rule/manage");
	/** Cancel or trigger a scheduled event ({@code <account>/x/schedule/<id>}). */
	public static final AString SCHEDULE_MANAGE = Strings.intern("schedule/manage");
	public static final AString HITL_REQUEST  = Strings.intern("hitl/request");
	/** Change a user's settings ({@code user:update-config}, {@code user:set-config}),
	 *  on {@code <did>/config}, or on {@code <did>/config/<key>} for one setting. */
	public static final AString USER_CONFIG = Strings.intern("user/config");
	public static final AString AGENT_CREATE  = Strings.intern("agent/create");
	public static final AString AGENT_REQUEST = Strings.intern("agent/request");
	public static final AString AGENT_MESSAGE = Strings.intern("agent/message");
	public static final AString AGENT_FORK    = Strings.intern("agent/fork");
	public static final AString AGENT_WRITE   = Strings.intern("agent/write");
	/** Run an agent's tool calls directly, with no model between ({@code agent:step}). */
	public static final AString ADMIN_AGENT   = Strings.intern("admin/agent");
	/** Trust a skill outside an agent's effective advertised skill surface. */
	public static final AString SKILL_LOAD    = Strings.intern("skill/load");
	/** Add an operation outside an agent's already declared tool surface. */
	public static final AString TOOL_LOAD     = Strings.intern("tool/load");
	public static final AString ADMIN_USER_CREATE   = Strings.intern("admin/user/create");
	public static final AString ADMIN_USER_DELETE   = Strings.intern("admin/user/delete");
	public static final AString ADMIN_USER_READ     = Strings.intern("admin/user/read");
	/** Authorise acting as a user, with that user's whole authority
	 *  ({@code user:sudo}). Scoped to the target user DID itself. */
	public static final AString ADMIN_SUDO     = Strings.intern("admin/sudo");
	/** Read out another user's whole stored state ({@code user:export}, the
	 *  source of {@code user:clone}). */
	public static final AString ADMIN_USER_EXPORT   = Strings.intern("admin/user/export");
	/** Fill an empty account from stored user state ({@code user:import}, the
	 *  target of {@code user:clone}). */
	public static final AString ADMIN_USER_IMPORT   = Strings.intern("admin/user/import");
	/** Add a sign-in key to another user's account ({@code user:authentication-add}),
	 *  which lets the key's holder sign in as that user. */
	public static final AString ADMIN_USER_AUTH_ADD =
		Strings.intern("admin/user/authentication-add");
	/** Revoke a sign-in key of another user's account
	 *  ({@code user:authentication-revoke}). */
	public static final AString ADMIN_USER_AUTH_REVOKE =
		Strings.intern("admin/user/authentication-revoke");
	/** Change any user's settings ({@code user:update-config}, {@code user:set-config}). */
	public static final AString ADMIN_USER_CONFIG = Strings.intern("admin/user/config");
	/** List the venue's adapters and modules ({@code venue:adapters}) — guarded
	 *  on {@code <venue DID>/adapters}. */
	public static final AString ADMIN_ADAPTER_READ = Strings.intern("admin/adapter/read");
	/** Venue-owned adapter and module lifecycle (enable/disable/configure,
	 *  module load/unload) — guarded on {@code <venue DID>/adapters}. */
	public static final AString ADMIN_ADAPTER_MANAGE = Strings.intern("admin/adapter/manage");
	/** Process-level graceful restart and executable venue-jar handoff — guarded
	 *  on {@code <venue DID>/process}. */
	public static final AString ADMIN_VENUE_RESTART = Strings.intern("admin/venue/restart");
	/** Online garbage collection of the venue's Etch store (covia#452) — guarded
	 *  on {@code <venue DID>/store}. */
	public static final AString ADMIN_VENUE_GC = Strings.intern("admin/venue/gc");
	/** Compact the venue's store, apart from collecting it — reserved, guarded
	 *  on {@code <venue DID>/store}. No operation of the venue checks it yet;
	 *  an embedder that compacts the store guards that with it. */
	public static final AString ADMIN_VENUE_COMPACT = Strings.intern("admin/venue/compact");
	/** Run code in the venue process: the parent of each runtime's leaf, such as
	 *  {@code admin/execute/python}, guarded on the venue resource that names the
	 *  code. */
	public static final AString ADMIN_EXECUTE = Strings.intern("admin/execute");
	/** See the venue's P2P node and the peers it knows (covia#587) — guarded
	 *  on {@code <venue DID>/p2p}. */
	public static final AString P2P_READ = Strings.intern("p2p/read");
	/** Connect the venue's P2P node to a peer (covia#587) — guarded on
	 *  {@code <venue DID>/p2p}. */
	public static final AString P2P_MANAGE = Strings.intern("p2p/manage");

	/** Private node references of the acting principal, on the account's x/p2p resource. */
	public static final AString P2P_SAVED_READ = Strings.intern("p2p/saved/read");
	public static final AString P2P_SAVED_SAVE = Strings.intern("p2p/saved/save");
	public static final AString P2P_SAVED_FORGET = Strings.intern("p2p/saved/forget");

	/** Inspect the venue's embedded Convex consensus peer. */
	public static final AString CONVEX_PEER_READ = Strings.intern("convex-peer/read");

	/** Start or stop the venue's operator-configured test peer. */
	public static final AString CONVEX_PEER_MANAGE = Strings.intern("convex-peer/manage");
	/** Read the venue host's Tailscale daemon: its state, the tailnet's
	 *  devices and who is behind an address — guarded on
	 *  {@code <venue DID>/tailscale}. */
	public static final AString TAILSCALE_READ = Strings.intern("tailscale/read");
	/** Have the venue dial any outbound target, unchecked by its outbound
	 *  guard — held by the venue itself, delegable on {@code <venue DID>/outbound}. */
	public static final AString ADMIN_OUTBOUND_BYPASS = Strings.intern("admin/outbound/bypass");
	/** Ordinary egress authority, scoped to the caller's outbound resource. */
	public static final AString OUTBOUND = Strings.intern("outbound");
	public static final AString OUTBOUND_HTTP = Strings.intern("outbound/http");
	public static final AString OUTBOUND_HTTP_GET = Strings.intern("outbound/http/get");
	public static final AString OUTBOUND_HTTP_POST = Strings.intern("outbound/http/post");
	public static final AString OUTBOUND_HTTP_PUT = Strings.intern("outbound/http/put");
	public static final AString OUTBOUND_HTTP_PATCH = Strings.intern("outbound/http/patch");
	public static final AString OUTBOUND_HTTP_DELETE = Strings.intern("outbound/http/delete");
	public static final AString OUTBOUND_HTTP_HEAD = Strings.intern("outbound/http/head");
	public static final AString OUTBOUND_HTTP_OPTIONS = Strings.intern("outbound/http/options");
	/** Open a WebSocket to another server, and send on it. */
	public static final AString OUTBOUND_WEBSOCKET = Strings.intern("outbound/websocket");

	/** Open and close WebSockets the venue keeps ({@code x/websocket/<name>}). */
	public static final AString WEBSOCKET_MANAGE = Strings.intern("websocket/manage");
	/** Send a message on a WebSocket the venue keeps. */
	public static final AString WEBSOCKET_SEND = Strings.intern("websocket/send");

	/** The venue-relative MCP management resource guarded by {@link #MCP_MANAGE}:
	 *  a delegation names it as {@code <venue DID>/v/mcp}. */
	public static final AString V_MCP = Strings.intern("v/mcp");

	/** Look up the owner's private notes about a token or agent. */
	public static final AString IDENTITY_READ = Strings.intern("identity/read");

	/** Local rooms in the owner's x/social/room namespace. Reading uses crud/read. */
	public static final AString SOCIAL_ROOM_CREATE = Strings.intern("social/room/create");
	public static final AString SOCIAL_ROOM_POST = Strings.intern("social/room/post");
	public static final AString SOCIAL_PUBLIC_ROOM_READ = Strings.intern("social/public/room/read");
	public static final AString SOCIAL_PUBLIC_ROOM_POST = Strings.intern("social/public/room/post");
	public static final AString ADMIN_SOCIAL_ROOM = Strings.intern("admin/social/room");

	/** Read a notification feed or inbox, manage subscriptions, clear deliveries or publish. */
	public static final AString NOTIFY_READ = Strings.intern("notify/read");
	public static final AString NOTIFY_SUBSCRIBE = Strings.intern("notify/subscribe");
	public static final AString NOTIFY_UPDATE = Strings.intern("notify/update");
	public static final AString NOTIFY_PUBLISH = Strings.intern("notify/publish");
}

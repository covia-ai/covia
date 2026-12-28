package covia.adapter;

import static covia.adapter.SettingRefusals.TYPED;
import static covia.adapter.SettingRefusals.assertNothingTyped;

import org.junit.jupiter.api.Test;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import covia.adapter.notify.NotificationAdapter;
import covia.adapter.tailscale.TailscaleAdapter;
import covia.adapter.websocket.WebSocketAdapter;

/**
 * What an operator typed is in no refusal of an adapter's settings: not a wrong
 * value, a name the operator chose, or a setting the adapter does not know.
 */
class SettingRefusalsTest {

	private static final ACell UNKNOWN = Maps.of(TYPED, TYPED);

	@Test void venueAdaptersNameTheSettingAndNeverWhatWasTyped() {
		AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		assertNothingTyped(P2PAdapter::new, UNKNOWN,
			Maps.of("join", TYPED), Maps.of("relay", TYPED), Maps.of("port", TYPED), Maps.of("pollMs", TYPED),
			Maps.of("port", 0, "url", TYPED), Maps.of("port", 0, "url", "tcp://" + TYPED + " x:1"),
			Maps.of("port", 0, "url", "tcp://localhost:1/" + TYPED), Maps.of("peers", TYPED),
			Maps.of("peers", Vectors.of(TYPED)), Maps.of("peers", Vectors.of(Maps.of(TYPED, TYPED))),
			Maps.of("peers", Vectors.of(Maps.of("did", TYPED, "address", "peer.example:1"))),
			Maps.of("peers", Vectors.of(Maps.of("did", did, "address", TYPED))),
			Maps.of("peers", Vectors.of(Maps.of("did", did, "address", TYPED + ":port"))),
			Maps.of("peers", Vectors.of(Maps.of("did", did, "address", "http://" + TYPED + "@peer.example:1"))));
		assertNothingTyped(ConvexAdapter::new, UNKNOWN, Maps.of("anyPeer", TYPED), Maps.of("timeoutMillis", TYPED),
			Maps.of("peer", "https://" + TYPED), Maps.of("peer", "tcp://" + TYPED + "@peer.example:1"), Maps.of("peer", TYPED + " x"));
		assertNothingTyped(ConvexPeerAdapter::new, UNKNOWN, Maps.of("testNetwork", TYPED), Maps.of("port", TYPED),
			Maps.of("genesisKey", TYPED));
		assertNothingTyped(HTTPAdapter::new, Maps.of("allowedHosts", TYPED), Maps.of("allowedHosts", Vectors.of(TYPED + " x")),
			Maps.of("blockedHosts", Vectors.of("ok", TYPED + " x")), Maps.of("maxRedirects", TYPED),
			Maps.of("maxResponseBytes", TYPED));
		assertNothingTyped(SkillsAdapter::new, Maps.of("defaultSkills", TYPED), Maps.of("defaultSkillsets", Vectors.of(Maps.of(TYPED, 1))));
		assertNothingTyped(PreferencesAdapter::new, UNKNOWN, Maps.of("maxBytes", TYPED), Maps.of("users", TYPED),
			Maps.of("users", Maps.of(TYPED, Maps.empty())), Maps.of("users", Maps.of("did:web:" + TYPED, TYPED)),
			Maps.of("users", Maps.of("did:web:" + TYPED, UNKNOWN)));
		assertNothingTyped(NotificationAdapter::new, UNKNOWN, Maps.of("maxUnread", TYPED));
		assertNothingTyped(WebSocketAdapter::new, UNKNOWN, Maps.of("maxPerUser", TYPED));
		assertNothingTyped(TailscaleAdapter::new, UNKNOWN, Maps.of("socket", Maps.of(TYPED, 1)));
		assertNothingTyped(FileAdapter::new, Maps.of("roots", TYPED));
	}

	@Test void oauthProvidersAreNamedByTheirPlace() {
		AString id = Strings.create("client");
		assertNothingTyped(OAuthAdapter::new, Maps.of("providers", TYPED), Maps.of("returnTo", TYPED), Maps.of("pendingTtlSecs", TYPED),
			provider(TYPED + " x", Maps.of("clientId", id)), provider(TYPED, Strings.create(TYPED)), provider(TYPED, Maps.empty()),
			provider(TYPED, Maps.of("clientId", id)), provider("google", Maps.of("clientId", id, "clientSecret", TYPED)),
			provider("google", Maps.of("clientId", id, "tokenEndpoint", "http://" + TYPED)),
			provider("google", Maps.of("clientId", id, "tokenEndpoint", "https://" + TYPED + " x")),
			provider("google", Maps.of("clientId", id, "scopes", TYPED)), provider("google", Maps.of("clientId", id, "pkce", TYPED)),
			provider("google", Maps.of("clientId", id, "params", TYPED)),
			provider("google", Maps.of("clientId", id, "params", Maps.of(TYPED, 1))));
	}

	private static ACell provider(String name, ACell settings) {
		return Maps.of("providers", Maps.of(name, settings));
	}
}

package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.ZoneId;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.api.Abilities;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.NotFoundException;
import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.SettingsChange;
import covia.venue.TestEngine;
import covia.venue.TimeZones;

/**
 * A user's settings ({@code user:update-config}, {@code user:set-config}): what
 * each operation changes, what it refuses, who may change them, and the zone
 * the venue then shows the user's dates in.
 */
class UserConfigTest {

	private static final Engine engine = TestEngine.ENGINE;
	private static final AString SYDNEY = Strings.create("Australia/Sydney");

	private static ACell run(String op, AMap<AString, ACell> input, RequestContext ctx) throws Exception {
		try {
			return engine.jobs().invokeInternal("v/ops/user/" + op, input, ctx).get(5, TimeUnit.SECONDS);
		} catch (ExecutionException e) {
			throw (Exception) e.getCause();
		}
	}

	private static ACell configOf(ACell result) {
		return RT.getIn(result, Fields.CONFIG);
	}

	@Test
	void aUserChangesTheirOwnSettings(TestInfo info) throws Exception {
		AString alice = TestEngine.uniqueDID(info);
		engine.getVenueState().users().create(alice);
		RequestContext self = RequestContext.of(alice);

		assertEquals(Maps.of(Fields.TIMEZONE, SYDNEY),
			configOf(run("update-config", Maps.of(Fields.SET, Maps.of(Fields.TIMEZONE, SYDNEY)), self)));
		assertEquals(SYDNEY, RT.getIn(engine.findAdapter(UserAdapter.class).info(self, Maps.empty()),
			Fields.CONFIG, Fields.TIMEZONE), "user:info shows it");
		assertEquals(ZoneId.of("Australia/Sydney"), engine.timeZoneOf(alice), "and the venue shows the user's dates in it");

		assertEquals(Maps.empty(), configOf(run("update-config",
			Maps.of(Fields.REMOVE, Vectors.of(Fields.TIMEZONE)), self)), "remove clears it");
		assertEquals(engine.timeZone(), engine.timeZoneOf(alice), "so the venue's zone applies again");
		assertNull(RT.getIn(engine.findAdapter(UserAdapter.class).info(self, Maps.empty()), Fields.CONFIG));

		assertEquals(Maps.of(Fields.TIMEZONE, "+05:30"),
			configOf(run("set-config", Maps.of(Fields.CONFIG, Maps.of(Fields.TIMEZONE, "+05:30")), self)),
			"an offset is a zone too, kept as given");
		assertEquals(Maps.empty(), configOf(run("set-config", Maps.of(Fields.CONFIG, Maps.empty()), self)),
			"set-config replaces them all");
	}

	@Test
	void malformedChangesAreRefusedWithTheirReason(TestInfo info) throws Exception {
		AString alice = TestEngine.uniqueDID(info);
		engine.getVenueState().users().create(alice);
		RequestContext self = RequestContext.of(alice);

		assertEquals(TimeZones.NOT_A_ZONE.formatted("Sydney"), assertThrows(Exception.class,
			() -> run("update-config", Maps.of(Fields.SET, Maps.of(Fields.TIMEZONE, "Sydney")), self)).getMessage());
		assertEquals(UserAdapter.UNKNOWN_SETTING.formatted("timezon", String.join(", ", UserAdapter.SETTINGS)),
			assertThrows(Exception.class,
				() -> run("update-config", Maps.of(Fields.SET, Maps.of("timezon", SYDNEY)), self)).getMessage());
		assertEquals(SettingsChange.NULL_SETTING.formatted(Fields.TIMEZONE), assertThrows(Exception.class,
			() -> run("set-config", Maps.of(Fields.CONFIG, Maps.of(Fields.TIMEZONE, null)), self)).getMessage());
		assertEquals(SettingsChange.SET_AND_REMOVED.formatted(Fields.TIMEZONE), assertThrows(Exception.class,
			() -> run("update-config", Maps.of(Fields.SET, Maps.of(Fields.TIMEZONE, SYDNEY),
				Fields.REMOVE, Vectors.of(Fields.TIMEZONE)), self)).getMessage());
		assertEquals(SettingsChange.CHANGE_REQUIRED, assertThrows(Exception.class,
			() -> run("update-config", Maps.empty(), self)).getMessage());
		assertEquals(Maps.empty(), engine.getVenueState().users().user(alice).config(), "nothing was changed");
	}

	/**
	 * Another principal needs user/config on the settings it changes: a grant
	 * on one setting covers changing that one, not replacing them all. An
	 * operator's admin/user/config covers any account.
	 */
	@Test
	void othersNeedUserConfigOnWhatTheyChange(TestInfo info) throws Exception {
		AKeyPair ownerKey = AKeyPair.generate();
		AKeyPair delegateKey = AKeyPair.generate();
		AString owner = UCAN.toDIDKey(ownerKey.getAccountKey());
		AString delegate = UCAN.toDIDKey(delegateKey.getAccountKey());
		engine.getVenueState().users().create(owner);
		engine.getVenueState().users().create(delegate);
		AMap<AString, ACell> setSydney = Maps.of(Fields.DID, owner, Fields.SET, Maps.of(Fields.TIMEZONE, SYDNEY));

		assertInstanceOf(AuthException.class, assertThrows(Exception.class,
			() -> run("update-config", setSydney, RequestContext.of(delegate))));

		long exp = (System.currentTimeMillis() / 1000) + 3600;
		AString jwt = UCAN.create(ownerKey, delegateKey.getAccountKey(), exp,
			Vectors.of(Capability.create(Strings.create(owner + "/config/timezone"), Abilities.USER_CONFIG)),
			Vectors.empty()).toJWT(ownerKey);
		RequestContext granted = engine.withTransportGrants(RequestContext.of(delegate), Vectors.of(jwt));
		assertEquals(Maps.of(Fields.TIMEZONE, SYDNEY), configOf(run("update-config", setSydney, granted)));
		assertInstanceOf(AuthException.class, assertThrows(Exception.class, () -> run("set-config",
			Maps.of(Fields.DID, owner, Fields.CONFIG, Maps.empty()), granted)), "the grant covers one setting, not all");

		assertEquals(Maps.empty(), configOf(run("set-config",
			Maps.of(Fields.DID, owner, Fields.CONFIG, Maps.empty()), engine.venueContext())), "an operator may");
		AString nobody = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
		assertInstanceOf(NotFoundException.class, assertThrows(Exception.class, () -> run("set-config",
			Maps.of(Fields.DID, nobody, Fields.CONFIG, Maps.empty()), engine.venueContext())), "only an account's");
	}
}

package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import covia.api.Fields;

/** What is taken for a credential, and what a record keeps of a field that takes a reference to one ({@link OutputRules}). */
public class CredentialsTest {

	@Test void namesInDoubtCount() {
		for (String name : new String[] {"Authorization", "PROXY-AUTHORIZATION", "Cookie", "Set-Cookie", "X-Api-Key",
				"x-auth", "X-Goog-Iam-Session", "client_secret", "accessToken"}) assertTrue(Credentials.isNamed(name), name);
		for (String name : new String[] {"Accept", "Content-Type", "Location", "ETag", "Date"}) assertFalse(Credentials.isNamed(name), name);
		for (String name : Credentials.HEADERS) assertTrue(Credentials.isNamed(name), name);
	}

	@Test void onlyTheFormsOfAReferenceAreShown() {
		for (String ref : new String[] {"s/NAME", "/s/my-key.1", "did:web:example.com:u:bob/s/NAME", "u:bob/s/NAME", "oauth/google",
				"did:key:z6MkMadeUp", "did:web:example.com:u:bob/x/crypto/mnemonics/z6MkMadeUp"}) {
			assertTrue(Credentials.isReference(ref), ref);
			assertEquals("'" + ref + "'", Credentials.shown(ref));
		}
		for (String other : new String[] {"", "NAME", "s/", "s/ab+cd/ef==", "s/a/b", "s/NAME extra", "x/s/NAME", "Bearer s/NAME", "0x00"}) {
			assertFalse(Credentials.isReference(other), other);
			assertEquals(Credentials.NOT_SHOWN, Credentials.shown(other));
		}
	}

	@Test void aFieldThatTakesAReferenceKeepsNothingElse() {
		AMap<AString, ACell> meta = Maps.of(Fields.OPERATION, Maps.of(Fields.SECRET_REFS,
			Vectors.of("seed", Vectors.of("auth", "secret"), Vectors.of("all", "*"), "headers", CVMLong.ONE)));
		OutputRules rules = OutputRules.of(meta);
		assertEquals(rules, OutputRules.fromCell(rules.toCell()));
		AMap<AString, ACell> kept = Maps.of("seed", "s/A", "auth", Maps.of("secret", "s/A", "kind", "bearer"),
			"all", Maps.of("X", "s/A"), "headers", Maps.of("Accept", "a", "X-Key", "s/A"), "other", "plain");
		assertEquals(kept, rules.redactInput(kept));
		assertEquals(kept, rules.redactOutput(kept));
		AMap<AString, ACell> given = Maps.of("seed", CVMLong.ONE, "auth", Maps.of("secret", "x", "kind", "bearer"),
			"all", Maps.of("X", Vectors.of("s/A")), "headers", Maps.of("Accept", "a", "X-Key", "x"), "other", "plain");
		AMap<AString, ACell> hidden = Maps.of("seed", Fields.HIDDEN, "auth", Maps.of("secret", Fields.HIDDEN, "kind", "bearer"),
			"all", Maps.of("X", Fields.HIDDEN), "headers", Maps.of("Accept", "a", "X-Key", Fields.HIDDEN), "other", "plain");
		assertEquals(hidden, rules.redactInput(given));
		assertEquals(hidden, rules.redactInput(hidden), "hiding again changes nothing");
		// A model may send an object as text
		assertEquals(Maps.of("auth", Fields.HIDDEN, "headers", Fields.HIDDEN),
			rules.redactInput(Maps.of("auth", "{\"secret\":\"x\"}", "headers", "{}")));
		// or in a list
		assertEquals(Maps.of("auth", Fields.HIDDEN, "all", Fields.HIDDEN, "headers", Fields.HIDDEN),
			rules.redactInput(Maps.of("auth", Vectors.of(Maps.of("secret", "x")), "all", Vectors.of("x"), "headers", Vectors.of("x"))));
		for (ACell input : new ACell[] {Strings.create("{\"seed\":\"x\"}"), Vectors.of(given)}) assertEquals(Fields.HIDDEN, rules.redactInput(input));
		assertEquals(Strings.create("plain"), rules.redactOutput(Strings.create("plain")));
	}
}

package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.exception.InvalidInputException;
import covia.utils.NearestNames;

/** Small helpers: how objects and tables are shown, how input is read, how a cluster's refusal is quoted. */
class ViewsAndInputTest {

	@Test
	void cleanHidesSecretValuesAndBookkeeping() {
		AMap<AString, ACell> secret = RT.castMap(JSON.parse("""
			{"kind":"Secret","metadata":{"name":"s","managedFields":[{}]},
			 "data":{"token":"c2VjcmV0"},"stringData":{"plain":"abc"}}"""));
		AMap<AString, ACell> shown = Views.clean(secret);
		assertNull(RT.getIn(shown, "metadata", "managedFields"));
		assertEquals(Strings.create(Views.HIDDEN.formatted(6)), RT.getIn(shown, "data", "token"));
		assertEquals(Strings.create(Views.HIDDEN.formatted(3)), RT.getIn(shown, "stringData", "plain"));

		AMap<AString, ACell> plain = Views.clean(RT.castMap(JSON.parse("""
			{"kind":"Secret","metadata":{"name":"s"},"data":{"token":"c2VjcmV0"}}""")));
		assertFalse(plain.containsKey(Strings.create("stringData")), "a field the Secret does not have is not added");
	}

	@Test
	void aTableKeepsDefaultColumnsAndAddsTheNamespaceWhenSpanning() {
		ACell table = JSON.parse("""
			{"kind":"Table",
			 "columnDefinitions":[{"name":"Name","priority":0},{"name":"IP","priority":1},{"name":"Age","priority":0}],
			 "rows":[{"cells":["web-1","10.0.0.1","5d"],"object":{"metadata":{"name":"web-1","namespace":"shop"}}}]}""");
		Views.Table spanning = Views.table(table, true);
		assertEquals("[\"Namespace\",\"Name\",\"Age\"]", JSON.toString(spanning.columns()));
		assertEquals("[[\"shop\",\"web-1\",\"5d\"]]", JSON.toString(spanning.rows()));
		assertEquals("[\"Name\",\"Age\"]", JSON.toString(Views.table(table, false).columns()));
	}

	@Test
	void aPlainListBecomesANameAndCreationTable() {
		ACell list = JSON.parse("{\"items\":[{\"metadata\":{\"name\":\"a\",\"creationTimestamp\":\"2026-01-01T00:00:00Z\"}}]}");
		assertEquals("[[\"a\",\"2026-01-01T00:00:00Z\"]]", JSON.toString(Views.fromList(list, false).rows()));
	}

	@Test
	void inputTakesAliasesAndTextNumbers() {
		KubeInput in = KubeInput.read("op", Maps.of("ns", "shop", "tail", "20", "dryRun", "true"),
			List.of("namespace", "tail", "dryRun"));
		assertEquals("shop", in.string("namespace"));
		assertEquals(20, in.integer("tail", 1, 100));
		assertTrue(in.flag("dryRun"));
		assertThrows(InvalidInputException.class, () -> in.integer("tail", 1, 10));
	}

	@Test
	void timesAreSecondsOrDurationsWithinBounds() {
		KubeInput in = KubeInput.read("op", Maps.of("since", "10m", "timeout", 45), List.of("since", "timeout", "for"));
		assertEquals(600, in.seconds("since", "refused", 1, 600));
		assertEquals(45, in.seconds("timeout", "refused", 0, 600));
		assertNull(in.seconds("for", "refused", 0, 600), "absent");
		assertEquals("refused", assertThrows(InvalidInputException.class, () -> in.seconds("since", "refused", 1, 599)).getMessage());
		for (String bad : List.of("soon", "0", "-5m", "5 fortnights")) {
			KubeInput other = KubeInput.read("op", Maps.of("since", bad), List.of("since"));
			assertThrows(InvalidInputException.class, () -> other.seconds("since", "refused", 1, 600), bad);
		}
		assertEquals("5m", Text.duration(300));
		assertEquals("90s", Text.duration(90));
		assertEquals("1h", Text.duration(3600));
	}

	@Test
	void inputRefusesUnknownAndDoubledFields() {
		InvalidInputException unknown = assertThrows(InvalidInputException.class,
			() -> KubeInput.read("op", Maps.of("namespce", "x"), List.of("namespace", "kind")));
		assertEquals(KubeInput.UNKNOWN_FIELD.formatted("op", "namespce", NearestNames.DID_YOU_MEAN.formatted("namespace"), "namespace, kind"),
			unknown.getMessage());
		InvalidInputException doubled = assertThrows(InvalidInputException.class,
			() -> KubeInput.read("op", Maps.of("namespace", "a", "ns", "b"), List.of("namespace")));
		assertEquals(KubeInput.DUPLICATE_FIELD.formatted("op", "namespace", "ns"), doubled.getMessage());
		assertThrows(InvalidInputException.class, () -> KubeInput.read("op", Strings.create("text"), List.of()));
	}

	@Test
	void theClustersMessageIsQuoted() {
		assertEquals(KubeClient.SAYS.formatted("pods \"x\" not found"),
			KubeClient.says("{\"kind\":\"Status\",\"message\":\"pods \\\"x\\\" not found\"}"));
		assertEquals(KubeClient.SAYS.formatted("spec.selector: Required value"),
			KubeClient.says("{\"kind\":\"Status\",\"details\":{\"causes\":[{\"field\":\"spec.selector\",\"message\":\"Required value\"}]}}"));
		assertEquals(KubeClient.SAYS.formatted("upstream down"), KubeClient.says("upstream down"));
		assertEquals("", KubeClient.says(""));
		assertEquals("", KubeClient.says(null));
		assertEquals("", KubeClient.says("{\"kind\":\"Status\",\"code\":503}"), "a Status with nothing to say");
	}
}

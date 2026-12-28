package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.util.JSON;

/** The selectors by which workloads and Services find their pods. */
class LabelSelectorTest {

	private static final ResourceType DEPLOYMENT =
		new ResourceType("apps", "v1", "Deployment", "deployments", "deployment", List.of(), true, true);

	private static ResourceType core(String kind) {
		return new ResourceType("", "v1", kind, kind.toLowerCase() + "s", "", List.of(), true, true);
	}

	private static ACell selecting(String selector) {
		return JSON.parse("{\"spec\":{\"selector\":" + selector + "}}");
	}

	@Test
	void aPlainMapSelectsOnAServiceAndAReplicationController() {
		ACell object = selecting("{\"tier\":\"web\",\"app\":\"shop\"}");
		assertEquals("app=shop,tier=web", LabelSelector.of(core("Service"), object));
		assertEquals("app=shop,tier=web", LabelSelector.of(core("ReplicationController"), object));
	}

	@Test
	void everyOtherKindSelectsByLabelsAndExpressions() {
		assertEquals("app=shop,tier in (web,api),env notin (test),track,!legacy", LabelSelector.of(DEPLOYMENT, selecting("""
			{"matchLabels":{"app":"shop"},"matchExpressions":[
			  {"key":"tier","operator":"In","values":["web","api"]},{"key":"env","operator":"NotIn","values":["test"]},
			  {"key":"track","operator":"Exists"},{"key":"legacy","operator":"DoesNotExist"}]}""")));
	}

	@Test
	void aSelectorThatCannotBeSaidSelectsNothing() {
		assertNull(LabelSelector.of(DEPLOYMENT, JSON.parse("{}")), "none");
		assertNull(LabelSelector.of(core("Service"), selecting("{}")), "an empty one");
		assertNull(LabelSelector.of(DEPLOYMENT, selecting("""
			{"matchLabels":{"app":"shop"},"matchExpressions":[{"key":"size","operator":"Near","values":["3"]}]}""")),
			"leaving out the term it does not know would select other pods");
	}

	@Test
	void labelsMatchWhenTheyHaveEveryPairSelected() {
		var selector = KubeObject.map(JSON.parse("{\"app\":\"shop\"}"));
		assertTrue(LabelSelector.matches(selector, JSON.parse("{\"app\":\"shop\",\"tier\":\"web\"}")));
		assertFalse(LabelSelector.matches(selector, JSON.parse("{\"app\":\"other\"}")));
		assertFalse(LabelSelector.matches(selector, JSON.parse("{}")));
	}
}

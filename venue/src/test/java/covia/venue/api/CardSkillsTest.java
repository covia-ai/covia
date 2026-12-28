package covia.venue.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.Map;

import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.Test;

import convex.core.data.ACell;
import convex.core.util.JSON;

/** The skills configured for an Agent Card ({@link CardSkills}). */
public class CardSkillsTest {

	private static final List<AgentSkill> OTHERWISE = List.of(A2ACodec.agentSkill("a", "A", "An agent"));

	@Test
	public void configuredSkillsAreListedAsGiven() {
		ACell configured = JSON.parse("""
			[{"id": "quote", "name": "Quotes", "description": "Prices a job",
			  "tags": ["sales"], "examples": ["Price a kitchen"]},
			 {"id": "book", "name": "Bookings", "description": "Books a visit"}]""");
		assertNull(CardSkills.problem(configured));
		assertEquals(List.of(
			new AgentSkill("quote", "Quotes", "Prices a job", List.of("sales"), List.of("Price a kitchen"),
				List.of(), List.of(), List.of()),
			new AgentSkill("book", "Bookings", "Books a visit", List.of(), List.of(), List.of(), List.of(), List.of())),
			CardSkills.of(configured, OTHERWISE));
	}

	@Test
	public void noneConfiguredMeansTheDefault_andAnEmptyListMeansNone() {
		assertNull(CardSkills.problem(null));
		assertSame(OTHERWISE, CardSkills.of(null, OTHERWISE));
		assertNull(CardSkills.problem(JSON.parse("[]")));
		assertEquals(List.of(), CardSkills.of(JSON.parse("[]"), OTHERWISE));
	}

	/** Each malformed setting has its reason, and a card that finds one stored lists the default. */
	@Test
	public void malformedSkillsAreRefusedWithTheirPosition() {
		String good = "{\"id\": \"a\", \"name\": \"A\", \"description\": \"d\"}";
		Map<String, String> reasons = Map.of(
			"{}", " " + CardSkills.NOT_AN_ARRAY,
			"[" + good + ", \"b\"]", CardSkills.NOT_A_SKILL.formatted(1),
			"[{\"name\": \"A\", \"description\": \"d\"}]", CardSkills.NEEDS_TEXT.formatted(0, "id"),
			"[{\"id\": \"a\", \"name\": 1, \"description\": \"d\"}]", CardSkills.NEEDS_TEXT.formatted(0, "name"),
			"[{\"id\": \"a\", \"name\": \"A\", \"description\": \"\"}]", CardSkills.NEEDS_TEXT.formatted(0, "description"),
			"[{\"id\": \"a\", \"name\": \"A\", \"description\": \"d\", \"tags\": \"x\"}]", CardSkills.NEEDS_STRINGS.formatted(0, "tags"),
			"[{\"id\": \"a\", \"name\": \"A\", \"description\": \"d\", \"examples\": [1]}]", CardSkills.NEEDS_STRINGS.formatted(0, "examples"),
			"[" + good + ", " + good + "]", CardSkills.REPEATED_ID.formatted(1, "a"));
		reasons.forEach((configured, reason) -> {
			assertEquals(reason, CardSkills.problem(JSON.parse(configured)), configured);
			assertSame(OTHERWISE, CardSkills.of(JSON.parse(configured), OTHERWISE), configured);
		});
	}
}

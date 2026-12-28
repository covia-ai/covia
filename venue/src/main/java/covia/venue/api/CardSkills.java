package covia.venue.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.a2aproject.sdk.spec.AgentSkill;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.api.Fields;

/**
 * The skills an A2A Agent Card lists, as configured: {@code a2a.agentInfo.skills}
 * for the venue's own card and {@code a2a.skills} in an agent's config, an array
 * of {@code {id, name, description, tags?, examples?}} (docs/CONFIG.md, "A2A
 * protocol"). They describe the agent to other agents and grant nothing.
 */
public final class CardSkills {

	/** Where a card's skills are configured. */
	public static final AString SKILLS = Strings.intern("skills");

	private static final AString TAGS = Strings.intern("tags");
	private static final AString EXAMPLES = Strings.intern("examples");

	/** The fields of a configured skill. */
	public static final Set<String> SKILL_FIELDS = Set.of("id", "name", "description", "tags", "examples");

	/** Why configured skills are refused: they are not a list. */
	public static final String NOT_AN_ARRAY = "must be an array of skills";

	/** Why a skill is refused: its position in the list. */
	public static final String NOT_A_SKILL = "[%d] must be an object with id, name and description";

	/** Why a skill is refused: its position, and the field missing or malformed. */
	public static final String NEEDS_TEXT = "[%d].%s must be a non-empty string";

	/** Why a skill is refused: its position, and the field that is not a list of strings. */
	public static final String NEEDS_STRINGS = "[%d].%s must be an array of strings";

	/** Why a skill is refused: its position, and the id an earlier one has. */
	public static final String REPEATED_ID = "[%d].id repeats \"%s\"";

	private CardSkills() {}

	/**
	 * What is wrong with configured skills, or null when they are well-formed
	 * or absent. The reason continues the path of the setting it is about.
	 */
	public static String problem(ACell configured) {
		if (configured == null) return null;
		if (!(configured instanceof AVector<?> entries)) return " " + NOT_AN_ARRAY;
		Set<AString> ids = new HashSet<>();
		for (long i = 0; i < entries.count(); i++) {
			if (!(entries.get(i) instanceof AMap<?, ?> skill)) return NOT_A_SKILL.formatted(i);
			for (AString field : List.of(Fields.ID, Fields.NAME, Fields.DESCRIPTION)) {
				if (!(skill.get(field) instanceof AString text) || text.isEmpty()) return NEEDS_TEXT.formatted(i, field);
			}
			for (AString field : List.of(TAGS, EXAMPLES)) {
				if (!isStrings(skill.get(field))) return NEEDS_STRINGS.formatted(i, field);
			}
			AString id = RT.ensureString(skill.get(Fields.ID));
			if (!ids.add(id)) return REPEATED_ID.formatted(i, id);
		}
		return null;
	}

	/**
	 * The skills a card lists: those configured, or {@code otherwise} when none
	 * are or they have a {@link #problem}, as a config stored before they were
	 * checked may. An empty list is a choice to list none.
	 */
	static List<AgentSkill> of(ACell configured, List<AgentSkill> otherwise) {
		if (configured == null || problem(configured) != null) return otherwise;
		AVector<ACell> entries = RT.ensureVector(configured);
		List<AgentSkill> skills = new ArrayList<>((int) entries.count());
		for (ACell skill : entries) {
			skills.add(new AgentSkill(text(skill, Fields.ID), text(skill, Fields.NAME), text(skill, Fields.DESCRIPTION),
				strings(RT.getIn(skill, TAGS)), strings(RT.getIn(skill, EXAMPLES)), List.of(), List.of(), List.of()));
		}
		return skills;
	}

	private static String text(ACell skill, AString field) {
		return RT.getIn(skill, field).toString();
	}

	private static boolean isStrings(ACell value) {
		if (value == null) return true;
		if (!(value instanceof AVector<?> entries)) return false;
		for (long i = 0; i < entries.count(); i++) {
			if (!(entries.get(i) instanceof AString)) return false;
		}
		return true;
	}

	private static List<String> strings(ACell value) {
		if (value == null) return List.of();
		List<String> strings = new ArrayList<>();
		for (ACell entry : RT.ensureVector(value)) strings.add(entry.toString());
		return strings;
	}
}

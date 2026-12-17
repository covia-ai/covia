package covia.venue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.InvalidInputException;

/**
 * A change to a map of settings, as an operation's input gives it:
 * {@code set}, settings that each replace that setting, and {@code remove},
 * the names of settings to clear. The rest are kept. A setting is cleared only
 * by naming it in {@code remove}, never by setting it to null, so settings a
 * caller gives are checked as those it would set in full.
 *
 * @param set the settings to set, empty for none
 * @param remove the settings to clear
 */
public record SettingsChange(AMap<AString, ACell> set, List<AString> remove) {

	public static final String CHANGE_REQUIRED = "Give set, remove or both";
	public static final String SET_AND_REMOVED = "'%s' is both set and removed";
	public static final String REMOVE_NOT_A_LIST = "remove must be a list of setting names";
	/** Refusal of a setting given as null: the reason names how to clear it. */
	public static final String NULL_SETTING = "'%s' is null: to clear a setting, name it in remove";

	/**
	 * Reads {@code set} and {@code remove} from {@code input}.
	 *
	 * @param settingsProblem what is wrong with settings given in a field,
	 *        such as unknown or null ones, or null when they are well-formed
	 * @param nameProblem what is wrong with a setting name, or null when it
	 *        names a setting
	 * @throws InvalidInputException when neither is given, or either is malformed
	 */
	public static SettingsChange of(ACell input, Function<ACell, String> settingsProblem,
			Function<AString, String> nameProblem) {
		ACell setCell = RT.getIn(input, Fields.SET);
		ACell removeCell = RT.getIn(input, Fields.REMOVE);
		if (setCell == null && removeCell == null) throw new InvalidInputException(CHANGE_REQUIRED);
		AMap<AString, ACell> set = Maps.empty();
		if (setCell != null) {
			String problem = settingsProblem.apply(setCell);
			if (problem != null) throw new InvalidInputException(problem);
			set = RT.ensureMap(setCell);
		}
		List<AString> remove = new ArrayList<>();
		if (removeCell != null) {
			if (!(removeCell instanceof AVector<?> names)) throw new InvalidInputException(REMOVE_NOT_A_LIST);
			for (ACell cell : names) {
				AString name = RT.ensureString(cell);
				if (name == null) throw new InvalidInputException(REMOVE_NOT_A_LIST);
				String problem = nameProblem.apply(name);
				if (problem != null) throw new InvalidInputException(problem);
				if (set.containsKey(name)) throw new InvalidInputException(SET_AND_REMOVED.formatted(name));
				remove.add(name);
			}
		}
		return new SettingsChange(set, List.copyOf(remove));
	}

	/** The names of the settings this changes, set or cleared. */
	public List<AString> names() {
		List<AString> names = new ArrayList<>(remove);
		names.addAll(set.keySet());
		return names;
	}

	/** {@code current} with this change applied; {@code current} may be null, for no settings. */
	public AMap<AString, ACell> applyTo(AMap<AString, ACell> current) {
		AMap<AString, ACell> after = (current != null) ? current : Maps.empty();
		for (AString name : remove) after = after.dissoc(name);
		for (var entry : set.entrySet()) after = after.assoc(entry.getKey(), entry.getValue());
		return after;
	}
}

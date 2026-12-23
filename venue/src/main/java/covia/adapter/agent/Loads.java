package covia.adapter.agent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.api.Fields;
import covia.exception.InvalidInputException;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * The loads phase of assembly (AGENT_CONTEXT.md §4): explicit persistent
 * loads resolve into an appended event once, while declared volatile loads
 * are observed per inference and append a new event only when their rendered
 * value changes. Tool contributions and dispatch routes are derived alongside
 * the active loads view.
 *
 * <p><b>Entry shape.</b> A loads entry is {@code key → spec}. By default the
 * key is the reference the entry renders (a lattice path, an asset, a
 * content ref). A spec may instead declare its own source — exactly one of
 * {@code ref}, {@code text}, {@code op} (+ {@code input}) or {@code job}
 * (+ {@code path}) — in which case the key is just the entry's identity: the
 * argument {@code context_unload} takes. The forms are the entry grammar of
 * §6.2; a loads tier is the same grammar keyed for unloading.</p>
 *
 * <p><b>Shape in the prompt.</b> A skill is instruction and renders as a
 * system element. An operator-stamped trusted entry does likewise. Every
 * untrusted value — the agent's own workspace included — renders inside one
 * aggregate {@code pinned_context} or {@code loaded_context} tool result for
 * its band. A skill's own context entries remain data.</p>
 *
 * <p><b>Placement.</b> An entry is <i>volatile</i> when it declares
 * {@code volatile: true}, or is an {@code op} entry and does not declare
 * {@code volatile: false}. Volatile entries are watched before an inference;
 * a changed value is appended to conversation, while an unchanged value adds
 * no prompt bytes. A volatile result renders <b>within its budget whatever its shape</b>: a
 * structured value through the explorer as always, a string cut at the
 * budget with a visible trailer. Resolution runs in load order — oldest
 * first, undated (configured) entries before dated ones. Pinned entries keep
 * that vector order; agent-managed entries are keyed in a map so their exact
 * unload handles are unambiguous.</p>
 *
 * <p>Agent-managed, non-volatile entries are resolved once and persisted as
 * conversation events. Operator-pinned and legacy unmarked entries are
 * materialised only while building a frame's initial rendered prefix.
 * Volatile declarations are resolved on every call, but their values are
 * retained as frame observations rather than rebuilt as a disposable tail.</p>
 */
public final class Loads {

	private Loads() {}

	static final AString K_KIND                 = Strings.intern("kind");
	static final AString KIND_TOOLS             = Strings.intern("tools");
	/** Materialised {@code [{operation, definition}]} for a load's tools. */
	static final AString K_TOOL_BINDINGS        = Strings.intern("toolBindings");
	private static final AString K_STATUS       = Strings.intern("status");
	private static final AString K_TRUNCATED    = Strings.intern("truncated");
	private static final AString K_DEDUPLICATED = Strings.intern("deduplicated");
	private static final AString K_BAND         = Strings.intern("band");
	private static final AString BAND_LIVE      = Strings.intern("live");
	private static final AString BAND_OBSERVATION = Strings.intern("observation");
	private static final String OBSERVATION_PREFIX = "loads:";

	/** Whether observation {@code id} is of a value that the agent loaded, in {@code loads}. */
	static boolean agentObserves(AMap<AString, ACell> loads, AString id) {
		String text = id.toString();
		return text.startsWith(OBSERVATION_PREFIX)
			&& isAgentManaged(loads.get(Strings.create(text.substring(OBSERVATION_PREFIX.length()))));
	}

	/** The entry-source fields a spec may declare (AGENT_CONTEXT.md §6.2). */
	static final AString K_REF      = Fields.REF;
	static final AString K_TEXT     = Fields.TEXT;
	static final AString K_OP       = Fields.OP;
	static final AString K_INPUT    = Fields.INPUT;
	static final AString K_JOB      = Strings.intern("job");
	static final AString K_PATH     = Fields.PATH;
	static final AString K_REQUIRED = Fields.REQUIRED;
	static final AString K_LABEL    = Fields.LABEL;
	/** Watched placement: resolve before inference and append only on change. */
	static final AString K_VOLATILE = Strings.intern("volatile");
	static final AString K_TS       = Strings.intern("ts");
	/** Instruction authority, stamped by the declaration boundary. */
	static final AString K_TRUSTED  = Strings.intern("trusted");
	/** Ownership marker written only by agent-side context/skill loads. */
	static final AString K_AGENT_MANAGED = Strings.intern("agentManaged");
	/** Declared by the agent's config, so the harness reads it: stamped by the
	 *  declaration boundary on every tier, true only for {@code config.loads}. */
	static final AString K_CONFIGURED = Strings.intern("configured");
	/** The non-volatile value has already been appended to conversation. */
	static final AString K_APPENDED = Strings.intern("appended");

	private static final AString[] SOURCE_KEYS = { K_REF, K_TEXT, K_OP, K_JOB };
	private static final AString[] ENTRY_KEYS  = { K_REF, K_TEXT, K_OP, K_INPUT, K_JOB, K_PATH, K_REQUIRED };

	/**
	 * One inference's active-load view: unappended stable instructions as system
	 * elements, unappended stable data as aggregate-ready entries, canonical
	 * watched-observation candidates, and the tools contributed by every active
	 * load. Entries already persisted in conversation contribute metadata and
	 * tools, but no duplicate content elements.
	 */
	public record Snapshot(AVector<ACell> instructionElements, AVector<ACell> exchanges,
			AVector<ACell> observations,
			ToolPalette.Palette toolPalette, AMap<AString, ACell> pinnedToolIndex,
			AVector<ACell> diagnostics, AMap<AString, ACell> effectiveLoads) {
		public static final Snapshot EMPTY = new Snapshot(
			null, null, null, null, null, null, null);

		public Snapshot {
			instructionElements = (instructionElements != null) ? instructionElements : Vectors.empty();
			exchanges = (exchanges != null) ? exchanges : Vectors.empty();
			observations = (observations != null) ? observations : Vectors.empty();
			toolPalette = (toolPalette != null) ? toolPalette : ToolPalette.Palette.EMPTY;
			pinnedToolIndex = (pinnedToolIndex != null) ? pinnedToolIndex : Maps.empty();
			diagnostics = (diagnostics != null) ? diagnostics : Vectors.empty();
			effectiveLoads = (effectiveLoads != null) ? effectiveLoads : Maps.empty();
		}

		public AVector<ACell> tools() { return toolPalette.tools(); }
		public AMap<AString, ACell> toolIndex() { return toolPalette.toolIndex(); }
		public AVector<ACell> toolProvenance() { return toolPalette.provenance(); }
		public AString operation(String name) { return toolPalette.operation(name); }
		public AString activityLabel(String name) { return toolPalette.activityLabel(name); }

		/** The live surface in provider-message form. */
		@SuppressWarnings("unchecked")
		public AVector<ACell> elements() {
			return (AVector<ACell>) instructionElements.concat(
				ContextAssembler.contextExchanges(exchanges));
		}
	}

	/** One explicit load rendered once, plus the tier carrying its append marker. */
	public record Append(AMap<AString, ACell> loads, AVector<ACell> messages) {}

	// ========== Entry specs ==========

	/**
	 * Validates a spec's declared source and placement — at most one of
	 * {@code ref}/{@code text}/{@code op}/{@code job}, each a string;
	 * {@code input} only with {@code op}; {@code volatile} a boolean. A bad
	 * declaration is a configuration error and throws with the entry named.
	 */
	public static void validateSpec(AMap<AString, ACell> spec, String which, AString key) {
		int forms = 0;
		for (AString k : SOURCE_KEYS) {
			ACell v = spec.get(k);
			if (v == null) continue;
			forms++;
			if (RT.ensureString(v) == null) {
				throw new InvalidInputException(which + " entry '" + key + "' " + k
					+ " must be a string, got " + v.getClass().getSimpleName());
			}
		}
		if (forms > 1) {
			throw new InvalidInputException(which + " entry '" + key
				+ "' must declare at most one of ref, text, op, job");
		}
		if (spec.get(K_INPUT) != null && spec.get(K_OP) == null) {
			throw new InvalidInputException(which + " entry '" + key + "' input needs an op");
		}
		ACell vol = spec.get(K_VOLATILE);
		if (vol != null && !(vol instanceof CVMBool)) {
			throw new InvalidInputException(which + " entry '" + key + "' volatile must be a boolean, got "
				+ vol.getClass().getSimpleName());
		}
		ACell trusted = spec.get(K_TRUSTED);
		if (trusted != null && !(trusted instanceof CVMBool)) {
			throw new InvalidInputException(which + " entry '" + key + "' trusted must be a boolean, got "
				+ trusted.getClass().getSimpleName());
		}
	}

	/** True when the spec declares its own source rather than rendering its key. */
	public static boolean declaresSource(AMap<AString, ACell> spec) {
		for (AString k : SOURCE_KEYS) {
			if (spec.get(k) != null) return true;
		}
		return false;
	}

	/**
	 * True when the entry is watched: declared {@code volatile: true}, or an
	 * {@code op} entry (resolved before every inference) that does not declare
	 * {@code volatile: false}. Watched output is appended only when it changes.
	 */
	public static boolean isVolatile(ACell spec) {
		if (!(spec instanceof AMap<?, ?> m)) return false;
		ACell v = m.get(K_VOLATILE);
		if (v instanceof CVMBool b) return b.booleanValue();
		return m.get(K_OP) != null;
	}

	/**
	 * True when the entry belongs to the agent-managed working set and may be
	 * removed with {@code context_unload}. Configured and session-mint entries
	 * are pinned. The timestamp fallback keeps pre-marker dynamic loads
	 * unloadable across an upgrade; new persistence boundaries always write the
	 * ownership marker explicitly.
	 */
	public static boolean isAgentManaged(ACell spec) {
		if (!(spec instanceof AMap<?, ?> m)) return false;
		ACell marked = m.get(K_AGENT_MANAGED);
		if (marked instanceof CVMBool b) return b.booleanValue();
		return m.get(K_TS) != null;
	}

	/**
	 * The entries whose content is not already in the conversation: all but the
	 * non-volatile entries appended there. A cached initial render holds only
	 * these, so rebuilding it leaves what the conversation holds where it is
	 * (AGENT_CONTEXT.md §3.1). The same map when none is appended.
	 */
	static AMap<AString, ACell> outsideConversation(AMap<AString, ACell> loads) {
		if (loads == null) return Maps.empty();
		AMap<AString, ACell> outside = loads;
		for (var entry : loads.entrySet()) {
			ACell meta = entry.getValue();
			if (!isVolatile(meta) && isAppended(meta)) {
				outside = outside.dissoc(entry.getKey());
			}
		}
		return outside;
	}

	/** True when the entry's content was appended to its frame's conversation. */
	static boolean isAppended(ACell spec) {
		return spec instanceof AMap<?, ?> m && CVMBool.TRUE.equals(m.get(K_APPENDED));
	}

	/** True only when a trusted declaration boundary stamped this data load. */
	static boolean isTrusted(ACell spec) {
		return !isAgentManaged(spec)
			&& spec instanceof AMap<?, ?> m && CVMBool.TRUE.equals(m.get(K_TRUSTED));
	}

	/** True only when the agent's config declared the load ({@link #K_CONFIGURED}). */
	static boolean isConfigured(ACell spec) {
		return spec instanceof AMap<?, ?> m && CVMBool.TRUE.equals(m.get(K_CONFIGURED))
			&& !isAgentManaged(spec);
	}

	/**
	 * Who reads each load's sources. Context assembly is the harness's, so the
	 * harness reads what the agent's config declares; what the agent or a
	 * caller added is read under the agent's caps (UCAN.md §5.4).
	 */
	public record Readers(RequestContext harness, RequestContext agent) {
		/** One context reading every load. */
		public static Readers of(RequestContext ctx) {
			return new Readers(ctx, ctx);
		}

		/** The context that reads {@code spec}'s sources. */
		RequestContext reading(ACell spec) {
			return isConfigured(spec) ? harness : agent;
		}
	}

	/** True when the load contributes tools but no message content. */
	static boolean isToolOnly(ACell spec) {
		return spec instanceof AMap<?, ?> m && KIND_TOOLS.equals(m.get(K_KIND));
	}

	/** The keys of the agent-managed entries outside {@code keep}, in load
	 *  order; none when {@code keep} is null. */
	static AVector<ACell> agentManagedExcept(AMap<AString, ACell> loads, Set<AString> keep) {
		AVector<ACell> keys = Vectors.empty();
		if (keep == null) return keys;
		for (Map.Entry<AString, ACell> entry : ordered(loads)) {
			if (isAgentManaged(entry.getValue()) && !keep.contains(entry.getKey())) keys = keys.conj(entry.getKey());
		}
		return keys;
	}

	/** True when at least one visible entry in a tier is agent-managed. */
	static boolean hasAgentManaged(AMap<AString, ACell> loads) {
		if (loads == null) return false;
		for (var entry : loads.entrySet()) {
			if (entry.getValue() != null && isAgentManaged(entry.getValue())) return true;
		}
		return false;
	}

	/**
	 * The context entry a non-skill load resolves through: the key itself (a
	 * reference), or the map entry the spec declares — carrying the spec's
	 * label when it gives one.
	 */
	static ACell entryFor(AString key, AMap<AString, ACell> spec) {
		if (!declaresSource(spec)) {
			// The compact string form is enough unless the declaration modifies
			// how that default reference is presented or whether it is required.
			AString label = RT.ensureString(spec.get(K_LABEL));
			ACell required = spec.get(K_REQUIRED);
			if (label == null && required == null) return key;
			AMap<AString, ACell> entry = Maps.of(K_REF, key);
			if (label != null) entry = entry.assoc(K_LABEL, label);
			if (required != null) entry = entry.assoc(K_REQUIRED, required);
			return entry;
		}
		AMap<AString, ACell> entry = Maps.empty();
		for (AString k : ENTRY_KEYS) {
			ACell v = spec.get(k);
			if (v != null) entry = entry.assoc(k, v);
		}
		AString label = RT.ensureString(spec.get(K_LABEL));
		return (label != null) ? entry.assoc(K_LABEL, label) : entry;
	}

	/**
	 * The effective loads in render order: by load time, oldest first — an
	 * undated (configured) entry before any dated one — then by key. Loading
	 * therefore appends; nothing already in context moves.
	 */
	static List<Map.Entry<AString, ACell>> ordered(AMap<AString, ACell> loads) {
		List<Map.Entry<AString, ACell>> out = new ArrayList<>();
		if (loads == null) return out;
		for (Map.Entry<AString, ACell> e : loads.entrySet()) out.add(e);
		out.sort(Comparator.comparingLong((Map.Entry<AString, ACell> e) -> tsOf(e.getValue()))
			.thenComparing(e -> e.getKey().toString()));
		return out;
	}

	private static long tsOf(ACell spec) {
		return (spec instanceof AMap<?, ?> m && m.get(K_TS) instanceof CVMLong l) ? l.longValue() : 0L;
	}

	// ========== Resolution ==========

	/**
	 * Resolves the effective loads. Contributed tools are deduplicated against
	 * {@code fixedNames} — the harness and configured tools, which a load may
	 * never shadow.
	 */
	public static Snapshot resolve(Engine engine, RequestContext ctx,
			AMap<AString, ACell> effectiveLoads, Set<String> fixedNames, AString dialect) {
		return resolve(engine, Readers.of(ctx), effectiveLoads, excluded(fixedNames), dialect, true);
	}

	/**
	 * Resolves the active load declarations for an inference. The metadata and
	 * watched observations are always refreshed. Stable content is resolved only
	 * when {@code materialiseLive} is true, which is exactly when the frame has no
	 * applicable rendered prefix.
	 */
	public static Snapshot resolveForInference(Engine engine, RequestContext ctx,
			AMap<AString, ACell> effectiveLoads, Set<String> fixedNames, AString dialect,
			boolean materialiseLive) {
		return resolve(engine, Readers.of(ctx), effectiveLoads, excluded(fixedNames), dialect, materialiseLive);
	}

	static Snapshot resolveForInference(Engine engine, Readers readers,
			AMap<AString, ACell> effectiveLoads, BiPredicate<String, AString> excluded, AString dialect,
			boolean materialiseLive) {
		return resolve(engine, readers, effectiveLoads, excluded, dialect, materialiseLive);
	}

	/** Resolves only contributed tool definitions and routes. No context source
	 * is read and no operation entry is invoked. */
	public static Snapshot describe(Engine engine, RequestContext ctx,
			AMap<AString, ACell> effectiveLoads, Set<String> fixedNames) {
		return describe(engine, Readers.of(ctx), effectiveLoads, excluded(fixedNames), true);
	}

	static Snapshot describe(Engine engine, Readers readers,
			AMap<AString, ACell> effectiveLoads, BiPredicate<String, AString> excluded,
			boolean resolvePinned) {
		if (effectiveLoads == null || effectiveLoads.count() == 0) return Snapshot.EMPTY;
		if (resolvePinned) effectiveLoads = materialiseInitial(engine, readers, effectiveLoads);
		ToolPalette.LoadPalette tools = ToolPalette.loadPalette(
			engine, readers, effectiveLoads, excluded, resolvePinned);
		return new Snapshot(null, null, null, tools.active(), tools.pinnedIndex(), null,
			effectiveLoads);
	}

	private static Snapshot resolve(Engine engine, Readers readers,
			AMap<AString, ACell> effectiveLoads, BiPredicate<String, AString> excluded, AString dialect,
			boolean materialiseLive) {
		if (effectiveLoads == null || effectiveLoads.count() == 0) return Snapshot.EMPTY;
		if (materialiseLive) effectiveLoads = materialiseInitial(engine, readers, effectiveLoads);
		ToolPalette.LoadPalette tools = ToolPalette.loadPalette(
			engine, readers, effectiveLoads, excluded, materialiseLive);
		Resolved resolved = resolveElements(engine, readers, effectiveLoads, dialect, materialiseLive);
		return new Snapshot(resolved.instructions(), resolved.exchanges(), resolved.observations(),
			tools.active(), tools.pinnedIndex(), resolved.diagnostics(), effectiveLoads);
	}

	/**
	 * Invalidates the derived part of agent-managed loads for a context that
	 * does not hold their appended events: a compacted one, whose summary stands
	 * for them, or a subgoal's, whose parent's conversation has them. Their
	 * declaration and ownership stay active, but the next initial render must
	 * resolve current content, skill contributions and tool definitions. Pinned
	 * entries remain byte-identical.
	 */
	@SuppressWarnings("unchecked")
	static AMap<AString, ACell> invalidateAgentMaterialisation(AMap<AString, ACell> loads) {
		if (loads == null || loads.isEmpty()) return (loads != null) ? loads : Maps.empty();
		AMap<AString, ACell> updated = loads;
		for (var entry : loads.entrySet()) {
			if (!(entry.getValue() instanceof AMap<?, ?> raw)) continue;
			AMap<AString, ACell> meta = (AMap<AString, ACell>) raw;
			if (!isAgentManaged(meta)) continue;
			AMap<AString, ACell> reset = meta
				.dissoc(K_APPENDED)
				.dissoc(K_TOOL_BINDINGS);
			if (Skills.isSkillEntry(meta)) {
				reset = reset
					.dissoc(Fields.TOOLS)
					.dissoc(Skills.K_SKILLS)
					.dissoc(Skills.K_SKILLSETS)
					.dissoc(Skills.K_CONTENT_ID)
					.dissoc(AbstractLLMAdapter.K_LABEL);
			}
			if (reset != meta) updated = updated.assoc(entry.getKey(), reset);
		}
		return updated;
	}

	/** Materialises the declarations used by any initial context load. This is
	 * the common path for a new frame, a cache rebuild and post-compaction
	 * loading. All source reads happen before the caller enters its atomic frame
	 * update. */
	@SuppressWarnings("unchecked")
	private static AMap<AString, ACell> materialiseInitial(Engine engine,
			Readers readers, AMap<AString, ACell> loads) {
		AMap<AString, ACell> updated = loads;
		for (var entry : loads.entrySet()) {
			if (!(entry.getValue() instanceof AMap<?, ?> raw)) continue;
			AMap<AString, ACell> meta = (AMap<AString, ACell>) raw;
			meta = materialiseEntry(engine, readers.reading(meta), entry.getKey(), meta);
			if (meta != entry.getValue()) updated = updated.assoc(entry.getKey(), meta);
		}
		return updated;
	}

	/** One declaration through the same materialisation path used by both an
	 * explicit load and an initial context render. */
	private static AMap<AString, ACell> materialiseEntry(Engine engine,
			RequestContext ctx, AString key, AMap<AString, ACell> meta) {
		boolean incompleteSkill = Skills.isSkillEntry(meta)
			&& (!meta.containsKey(Fields.TOOLS)
				|| !meta.containsKey(Skills.K_SKILLS)
				|| !meta.containsKey(Skills.K_SKILLSETS)
				|| !(isAppended(meta) || meta.containsKey(Skills.K_CONTENT_ID)));
		if (incompleteSkill) meta = Skills.materialiseLoadMeta(engine, ctx, key, meta);
		if (meta.get(Fields.TOOLS) != null && !meta.containsKey(K_TOOL_BINDINGS)) {
			meta = ToolPalette.materialiseLoadToolBindings(engine, ctx, meta);
		}
		return meta;
	}

	/** Installs refreshed derived metadata onto matching frame-owned entries.
	 * This is a pure transform for the same atomic update that installs the
	 * replacement rendered prefix. */
	@SuppressWarnings("unchecked")
	static AMap<AString, ACell> applyMaterialisedMetadata(
			AMap<AString, ACell> frameLoads, AMap<AString, ACell> effectiveLoads) {
		if (frameLoads == null || frameLoads.isEmpty() || effectiveLoads == null) {
			return (frameLoads != null) ? frameLoads : Maps.empty();
		}
		AMap<AString, ACell> updated = frameLoads;
		for (var entry : frameLoads.entrySet()) {
			if (!(entry.getValue() instanceof AMap<?, ?> raw)) continue;
			AMap<AString, ACell> current = (AMap<AString, ACell>) raw;
			if (!isAgentManaged(current)) continue;
			boolean needsMetadata = (Skills.isSkillEntry(current)
				&& (!current.containsKey(Fields.TOOLS)
					|| !current.containsKey(Skills.K_SKILLS)
					|| !current.containsKey(Skills.K_SKILLSETS)))
				|| (current.get(Fields.TOOLS) != null
					&& !current.containsKey(K_TOOL_BINDINGS));
			if (!needsMetadata) continue;
			ACell replacement = effectiveLoads.get(entry.getKey());
			if (replacement instanceof AMap<?, ?> && isAgentManaged(replacement)
					&& !replacement.equals(current)) {
				updated = updated.assoc(entry.getKey(), replacement);
			}
		}
		return updated;
	}

	/**
	 * Resolves one newly loaded non-volatile entry and marks it as appended in
	 * the same tier value that the runtime persists with the resulting turns.
	 * A later inference therefore retains the conversation event without
	 * reading the source again. Watched entries deliberately stay unmarked; the
	 * observation transform resolves and appends them only when their value changes.
	 */
	@SuppressWarnings("unchecked")
	static Append append(Engine engine, RequestContext ctx,
			AMap<AString, ACell> loads, AString key, AString dialect, AString eventId) {
		if (loads == null || key == null || !(loads.get(key) instanceof AMap<?, ?> raw)) {
			return new Append((loads != null) ? loads : Maps.empty(), Vectors.empty());
		}
		AMap<AString, ACell> meta = (AMap<AString, ACell>) raw;
		// Explicit and initial loads share one materialisation path. Tool metadata
		// follows load state, not content volatility, and is retained even when
		// content is watched.
		meta = materialiseEntry(engine, ctx, key, meta);
		loads = loads.assoc(key, meta);
		if (isVolatile(meta)) return new Append(loads, Vectors.empty());
		Resolved resolved = resolveElements(engine, Readers.of(ctx), Maps.of(key, meta), dialect, true);
		AVector<ACell> messages = (AVector<ACell>) resolved.instructions().concat(
			ContextAssembler.contextExchanges(resolved.exchanges(), eventId));
		return new Append(loads.assoc(key, meta.assoc(K_APPENDED, CVMBool.TRUE)), messages);
	}

	private static BiPredicate<String, AString> excluded(Set<String> names) {
		return (names != null) ? (name, owner) -> names.contains(name) : (name, owner) -> false;
	}

	/**
	 * The initial live surface every stable loads entry renders to — instruction
	 * elements, then aggregate-ready entries — in load order. This is the single place that knows about
	 * entry kinds:
	 * <ul>
	 *   <li><b>Skill entries</b> ({@code skill: true}): an unapplied entry resolves
	 *       from the entry key and renders as a system skill element plus its
	 *       body; the skill's own context entries follow as data entries from
	 *       the skill. Failures are <b>visible</b> — a skill the agent loaded
	 *       must not silently disappear. A skill reached under two addresses
	 *       renders once (content-identity dedup).</li>
	 *   <li><b>Everything else</b>: standard context-entry resolution of the
	 *       key, or of the source the spec declares. Operator-trusted values are
	 *       system instructions; all others are tool-result entries. Optional
	 *       pinned absence remains visible; dynamic absence is skipped.</li>
	 * </ul>
	 * Entries already appended are skipped without reading their source. Watched
	 * entries are returned only as canonical {@link Snapshot#observations()}.
	 */
	public static AVector<ACell> elements(Engine engine, RequestContext ctx,
			AMap<AString, ACell> loads, AString dialect) {
		Resolved r = resolveElements(engine, Readers.of(ctx), loads, dialect, true);
		return r.instructions().concat(r.exchanges());
	}

	private record Resolved(AVector<ACell> instructions, AVector<ACell> exchanges,
			AVector<ACell> observations,
			AVector<ACell> diagnostics) {}

	private record Element(AVector<ACell> instructions, AVector<ACell> exchanges,
			String status, boolean deduplicated) {}

	@SuppressWarnings("unchecked")
	private static Resolved resolveElements(Engine engine, Readers readers,
			AMap<AString, ACell> loads, AString dialect, boolean materialiseLive) {
		AVector<ACell> instructions = Vectors.empty();
		AVector<ACell> exchanges = Vectors.empty();
		AVector<ACell> observations = Vectors.empty();
		AVector<ACell> diagnostics = Vectors.empty();
		if (loads == null || loads.count() == 0) {
			return new Resolved(instructions, exchanges, observations, diagnostics);
		}
		ContextLoader loader = new ContextLoader(engine);
		Set<convex.core.data.Hash> seenSkillIds = new HashSet<>();
		long observationOrder = 0;
		for (Map.Entry<AString, ACell> entry : ordered(loads)) {
			AString key = entry.getKey();
			AMap<AString, ACell> meta = (AMap<AString, ACell>) entry.getValue();
			long entryBudget = AbstractLLMAdapter.clampLoadBudget(meta.get(AbstractLLMAdapter.K_BUDGET));
			boolean skill = Skills.isSkillEntry(meta);
			boolean toolOnly = isToolOnly(meta);
			boolean watched = isVolatile(meta);
			boolean agentManaged = isAgentManaged(meta);
			if (!watched && !materialiseLive) {
				diagnostics = diagnostics.conj(Maps.of(
					Fields.REF, key,
					K_KIND, Strings.create(skill ? "skill" : toolOnly ? "tools" : "load"),
					K_BAND, BAND_LIVE,
					Fields.BYTES, CVMLong.ZERO,
					AbstractLLMAdapter.K_BUDGET, CVMLong.create(entryBudget),
					K_STATUS, Strings.create("materialised"),
					K_TRUNCATED, CVMBool.FALSE,
					K_DEDUPLICATED, CVMBool.FALSE));
				continue;
			}
			if (!watched && isAppended(meta)) {
				diagnostics = diagnostics.conj(Maps.of(
					Fields.REF, key,
					K_KIND, Strings.create(skill ? "skill" : toolOnly ? "tools" : "load"),
					K_BAND, BAND_LIVE,
					Fields.BYTES, CVMLong.ZERO,
					AbstractLLMAdapter.K_BUDGET, CVMLong.create(entryBudget),
					K_STATUS, Strings.create("appended"),
					K_TRUNCATED, CVMBool.FALSE,
					K_DEDUPLICATED, CVMBool.FALSE));
				continue;
			}
			loader.beginTrace(entryBudget);
			Element resolved = element(engine, readers.reading(meta), loader, key, meta, seenSkillIds,
				dialect, agentManaged);
			boolean capped = false;
			AVector<ACell> messages = resolved.exchanges();
			if (watched) {
				// A watched result becomes durable when it changes, so cap it before
				// comparison and persistence. Structured values already use the
				// explorer; verbatim strings and skill bodies are cut here.
				AVector<ACell> bounded = Vectors.empty();
				for (long i = 0; i < messages.count(); i++) {
					ACell msg = messages.get(i);
					ACell cut = capped(msg, entryBudget);
					if (cut != msg) capped = true;
					bounded = bounded.conj(cut);
				}
				messages = bounded;
				AVector<ACell> trusted = Vectors.empty();
				for (long i = 0; i < resolved.instructions().count(); i++) {
					ACell msg = resolved.instructions().get(i);
					ACell cut = capped(msg, entryBudget);
					if (cut != msg) capped = true;
					trusted = trusted.conj(cut);
				}
				AString observationId = Strings.create(OBSERVATION_PREFIX + key);
				AString eventId = ContextAssembler.observationEventId(
					observationId, trusted, messages);
				AVector<ACell> event = (AVector<ACell>) trusted.concat(
					ContextAssembler.contextExchanges(messages, eventId));
				observations = observations.conj(ContextAssembler.observation(
					observationId, observationOrder++, event));
			} else {
				instructions = (AVector<ACell>) instructions.concat(resolved.instructions());
				exchanges = (AVector<ACell>) exchanges.concat(messages);
			}
			long bytes = 0;
			for (long i = 0; i < resolved.instructions().count(); i++) bytes += ContextAssembler.bytes(resolved.instructions().get(i));
			for (long i = 0; i < messages.count(); i++) bytes += ContextAssembler.bytes(messages.get(i));
			diagnostics = diagnostics.conj(Maps.of(
				Fields.REF, key,
				K_KIND, Strings.create(skill ? "skill" : toolOnly ? "tools" : "load"),
				K_BAND, watched ? BAND_OBSERVATION : BAND_LIVE,
				Fields.BYTES, CVMLong.create(bytes),
				AbstractLLMAdapter.K_BUDGET, CVMLong.create(entryBudget),
				K_STATUS, Strings.create(resolved.status()),
				K_TRUNCATED, CVMBool.create(loader.wasTruncated() || capped),
				K_DEDUPLICATED, CVMBool.create(resolved.deduplicated())));
		}
		return new Resolved(instructions, exchanges, observations, diagnostics);
	}

	@SuppressWarnings("unchecked")
	private static Element element(Engine engine, RequestContext ctx, ContextLoader loader,
			AString key, AMap<AString, ACell> meta, Set<convex.core.data.Hash> seenSkillIds,
			AString dialect, boolean agentManaged) {
		if (isToolOnly(meta)) {
			return new Element(Vectors.empty(), Vectors.empty(), "materialised", false);
		}
		if (!Skills.isSkillEntry(meta)) {
			boolean trusted = isTrusted(meta);
			ContextLoader.Resolved r = loader.resolveValue(entryFor(key, meta), ctx,
				!agentManaged || isVolatile(meta));
			if (r == null) {
				return new Element(Vectors.empty(), Vectors.empty(),
					loader.resolution().name().toLowerCase(), false);
			}
			if (trusted) {
				return new Element(Vectors.of(
					ContextAssembler.trustedContextMessage(dialect, r, key)), Vectors.empty(),
					loader.resolution().name().toLowerCase(), false);
			}
			return new Element(Vectors.empty(),
				Vectors.of(ContextAssembler.contextEntry(key, !agentManaged, r)),
				loader.resolution().name().toLowerCase(), false);
		}
		try {
			Skills.ResolvedSkill skill = Skills.resolveRef(engine, ctx, key);
			if (skill.id() != null && !seenSkillIds.add(skill.id())) {
				return new Element(Vectors.empty(), Vectors.empty(), "deduplicated", true);
			}
			AVector<ACell> body = Vectors.of(
				Skills.renderSkillMessage(dialect, skill.name(), key, skill.displayBody(), agentManaged));
			// The skill's own context entries are data it brings along: exchanges from the skill.
			AVector<ACell> exchanges = Vectors.empty();
			for (long i = 0; i < skill.contextEntries().count(); i++) {
				ContextLoader.Resolved r = loader.resolveValue(skill.contextEntries().get(i), ctx);
				if (r == null) continue;
				exchanges = exchanges.conj(ContextAssembler.contextEntry(key, !agentManaged, r));
			}
			return new Element(body, exchanges, "resolved", false);
		} catch (RuntimeException e) {
			AString label = RT.ensureString(meta.get(AbstractLLMAdapter.K_LABEL));
			return new Element(Vectors.of(Skills.skillErrorMessage(dialect,
				(label != null) ? label.toString() : key.toString(), key,
				ContextLoader.rootMessage(e), agentManaged)), Vectors.empty(), "unavailable", false);
		}
	}

	/**
	 * A volatile result cut to its budget (UTF-8 bytes of content), with one
	 * trailer naming what was left out and the two ways to get it. The same
	 * message when it already fits, or when it carries no content (the call
	 * metadata fields untouched. Never splits a surrogate pair.
	 */
	static ACell capped(ACell msg, long budget) {
		AString content = RT.ensureString(RT.getIn(msg, AbstractLLMAdapter.K_CONTENT));
		if (content == null) return msg;
		String s = content.toString();
		long size = s.getBytes(StandardCharsets.UTF_8).length;
		if (size <= budget) return msg;
		int cut = (int) Math.min(s.length(), budget);           // chars ≤ bytes, so a safe upper bound
		while (cut > 0 && s.substring(0, cut).getBytes(StandardCharsets.UTF_8).length > budget) cut--;
		if (cut > 0 && cut < s.length() && Character.isHighSurrogate(s.charAt(cut - 1))) cut--;
		String trailer = "\n… (" + (size - s.substring(0, cut).getBytes(StandardCharsets.UTF_8).length)
			+ " more bytes beyond this entry's budget of " + budget
			+ " — reload it with a larger budget, or fetch the value with a tool)";
		return RT.ensureMap(msg).assoc(AbstractLLMAdapter.K_CONTENT, Strings.create(s.substring(0, cut) + trailer));
	}

	private static AVector<ACell> vector(List<? extends ACell> cells) {
		AVector<ACell> out = Vectors.empty();
		for (ACell cell : cells) out = out.conj(cell);
		return out;
	}
}

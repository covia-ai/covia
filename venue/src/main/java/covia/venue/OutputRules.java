package covia.venue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.PassedInput;
import covia.api.Fields;
import covia.grid.Asset;
import covia.grid.Operation;

/**
 * What a job's record hides of its data, and what its output is checked
 * against, kept as the job was admitted so that a catalog change mid-job
 * changes neither: the fields its operation declares secret, hidden in its
 * input and output ({@code operation.secretFields}), and those that take a
 * reference to a secret, of which nothing else is kept
 * ({@code operation.secretRefs}); where the operation runs
 * another that its caller names, or returns another job's output, what is
 * secret there, where it lies in the job's own data ({@link AAdapter#passesOn},
 * {@link AAdapter#returnsOutputOf}); and the schema of the
 * output ({@code operation.output}, when the operator turns
 * {@code outputValidation} on).
 *
 * @param secretFields Names of the fields to hide in both, or null when none
 * @param secretRefs Paths where both keep a reference and hide anything else, or null
 *        when none. A path is a vector of field names, {@code "*"} standing for
 *        each name; in a map at its end, what is hidden is each value whose
 *        name says it is a credential ({@link Credentials#isNamed})
 * @param passedInput Paths to hide in the input as well, each a vector of
 *        field names, empty for the whole input; or null when none
 * @param passedInputRefs Paths to treat in the input as well as {@code secretRefs} are
 * @param passedOutput Paths to hide in the output as well, as {@code passedInput} is
 * @param passedOutputRefs Paths to treat in the output as well as {@code secretRefs} are
 * @param outputSchema The output's JSON Schema, or null when none
 */
public record OutputRules(AVector<ACell> secretFields, AVector<ACell> secretRefs,
		AVector<ACell> passedInput, AVector<ACell> passedInputRefs,
		AVector<ACell> passedOutput, AVector<ACell> passedOutputRefs, AMap<AString, ACell> outputSchema) {

	private static final Logger log = LoggerFactory.getLogger(OutputRules.class);

	/** Rules of an operation that declares none of them. */
	public static final OutputRules NONE = new OutputRules(null, null, null, null, null, null, null);

	static final AString OUTPUT_SCHEMA = Strings.intern("outputSchema");
	static final AString PASSED_INPUT = Strings.intern("passedInput");
	static final AString PASSED_INPUT_REFS = Strings.intern("passedInputRefs");
	static final AString PASSED_OUTPUT = Strings.intern("passedOutput");
	static final AString PASSED_OUTPUT_REFS = Strings.intern("passedOutputRefs");

	/**
	 * How many operations deep one is followed into those it runs. What is
	 * passed on beyond that is hidden whole, which also ends callables that
	 * lead back to themselves.
	 */
	static final int MAX_DEPTH = 16;

	/** The path of a value itself. */
	private static final AVector<ACell> WHOLE = Vectors.empty();

	/** In a path of {@code secretRefs}, each name of a map. */
	private static final AString EACH = Strings.intern("*");

	/** The rules an operation's metadata declares, without those of any operation it runs; {@link #NONE} for null metadata. */
	public static OutputRules of(AMap<AString, ACell> meta) {
		AVector<ACell> secret = RT.ensureVector(RT.getIn(meta, Fields.OPERATION, Fields.SECRET_FIELDS));
		AMap<AString, ACell> schema = RT.ensureMap(RT.getIn(meta, Fields.OPERATION, Fields.OUTPUT));
		return create(secret, paths(RT.getIn(meta, Fields.OPERATION, Fields.SECRET_REFS)), null, null, null, null, schema);
	}

	/** Declared {@code secretRefs} as paths: each is a field's name, or a vector of names. */
	private static AVector<ACell> paths(ACell declared) {
		AVector<ACell> paths = Vectors.empty();
		if (declared instanceof AVector<?> list) for (ACell path : list) {
			if (path instanceof AString) paths = paths.conj(Vectors.of(path));
			else if (path instanceof AVector<?>) paths = paths.conj(path);
		}
		return paths;
	}

	/**
	 * The rules of a job that {@code ctx} asks of the operation {@code meta}
	 * with {@code input}: what it declares, and what the operations it runs
	 * declare of what it passes on to them. Reads only what this venue holds,
	 * and evaluates no capability gate.
	 */
	public static OutputRules of(Engine engine, AMap<AString, ACell> meta, ACell input, RequestContext ctx) {
		return of(engine, meta, input, ctx.withInvocation(input, null), 0);
	}

	private static OutputRules of(Engine engine, AMap<AString, ACell> meta, ACell input, RequestContext ctx, int depth) {
		OutputRules own = of(meta);
		AAdapter adapter = engine.getAdapter(AAdapter.getAdapterName(meta));
		if (adapter == null) return own;
		PassedInput passed;
		OutputRules returned = NONE;
		try {
			passed = adapter.passesOn(ctx, meta, input);
			Blob job = adapter.returnsOutputOf(meta, input);
			if (job != null) returned = engine.jobs().rulesOf(job);
		} catch (RuntimeException e) {
			// What it passes on and returns is not known, so none of either is shown
			log.error("Adapter {} failed to say what {} passes on", adapter.getName(), AAdapter.getSubOperation(meta), e);
			return own.passing(Vectors.of(WHOLE), null, Vectors.of(WHOLE), null);
		}
		if (passed == null) return own.passing(null, null, returned.outputPaths(), returned.outputRefs());

		AVector<ACell> at = (passed.field() == null) ? WHOLE : Vectors.of(passed.field());
		// Text in place of an object may hold the object it was meant to be
		if (passed.field() != null && !(input instanceof AMap)) at = WHOLE;
		AMap<AString, ACell> inner = (depth < MAX_DEPTH) ? definition(engine, passed) : null;
		// The call may still run it, as when a gate admits the caller to it, or its definition is fetched
		if (inner == null) return own.passing(Vectors.of(at), null, passed.output() ? Vectors.of(WHOLE) : null, null);

		ACell innerInput = JobManager.applyDefaults(inner, (passed.field() == null) ? input : RT.getIn(input, passed.field()));
		OutputRules rules = of(engine, inner, innerInput, passed.ctx(), depth + 1);
		AVector<ACell> hiddenInput = Vectors.empty();
		AVector<ACell> inputRefs = below(at, rules.passedInputRefs);
		if (innerInput instanceof AMap) {
			if (rules.secretFields != null) for (ACell name : rules.secretFields) hiddenInput = hiddenInput.conj(at.conj(name));
			inputRefs = inputRefs.concat(below(at, rules.secretRefs));
		} else if (rules.secretFields != null || rules.secretRefs != null) {
			hiddenInput = hiddenInput.conj(at);
		}
		hiddenInput = hiddenInput.concat(below(at, rules.passedInput));
		return own.passing(hiddenInput, inputRefs, passed.output() ? rules.outputPaths() : null,
			passed.output() ? rules.outputRefs() : null);
	}

	/** {@code paths}, none when null, each from {@code at} on. */
	private static AVector<ACell> below(AVector<ACell> at, AVector<ACell> paths) {
		AVector<ACell> below = Vectors.empty();
		if (paths != null) for (ACell path : paths) below = below.conj(at.concat(RT.ensureVector(path)));
		return below;
	}

	/** An operation's own rules, with those for what it passes on and returns. */
	private OutputRules passing(AVector<ACell> input, AVector<ACell> inputRefs, AVector<ACell> output, AVector<ACell> outputRefs) {
		return create(secretFields, secretRefs, input, inputRefs, output, outputRefs, outputSchema);
	}

	/** The paths of all that is hidden in the output. */
	private AVector<ACell> outputPaths() {
		AVector<ACell> paths = (passedOutput == null) ? Vectors.empty() : passedOutput;
		if (secretFields != null) for (ACell name : secretFields) paths = paths.conj(Vectors.of(name));
		return paths;
	}

	/** The paths of all in the output that keeps a reference and nothing else. */
	private AVector<ACell> outputRefs() {
		AVector<ACell> own = (secretRefs == null) ? Vectors.empty() : secretRefs;
		return (passedOutputRefs == null) ? own : own.concat(passedOutputRefs);
	}

	/** The definition of the operation {@code passed} names, or null when it is not known here. */
	private static AMap<AString, ACell> definition(Engine engine, PassedInput passed) {
		if (passed.operation() == null) return null;
		try {
			Asset asset = engine.resolveLocalAsset(passed.operation(), passed.ctx());
			if (Operation.from(asset) == null) return null;
			String adapter = AAdapter.getAdapterName(asset.meta());
			return (adapter == null || engine.getAdapter(adapter) == null) ? null : asset.meta();
		} catch (RuntimeException e) {
			// The call itself will say why it cannot be resolved
			return null;
		}
	}

	/** The rules a job's entry keeps ({@link #toCell}); {@link #NONE} for null. */
	public static OutputRules fromCell(ACell cell) {
		return create(vector(cell, Fields.SECRET_FIELDS), vector(cell, Fields.SECRET_REFS),
			vector(cell, PASSED_INPUT), vector(cell, PASSED_INPUT_REFS),
			vector(cell, PASSED_OUTPUT), vector(cell, PASSED_OUTPUT_REFS), RT.ensureMap(RT.getIn(cell, OUTPUT_SCHEMA)));
	}

	private static AVector<ACell> vector(ACell cell, AString key) {
		return RT.ensureVector(RT.getIn(cell, key));
	}

	private static OutputRules create(AVector<ACell> secret, AVector<ACell> secretRefs, AVector<ACell> passedInput,
			AVector<ACell> passedInputRefs, AVector<ACell> passedOutput, AVector<ACell> passedOutputRefs,
			AMap<AString, ACell> schema) {
		OutputRules rules = new OutputRules(some(secret), some(secretRefs), some(passedInput), some(passedInputRefs),
			some(passedOutput), some(passedOutputRefs), (schema != null && schema.isEmpty()) ? null : schema);
		return rules.equals(NONE) ? NONE : rules;
	}

	private static AVector<ACell> some(AVector<ACell> values) {
		return (values != null && values.isEmpty()) ? null : values;
	}

	/** The rules as an entry keeps them, or null when there are none. */
	public AMap<AString, ACell> toCell() {
		AMap<AString, ACell> cell = Maps.empty();
		if (secretFields != null) cell = cell.assoc(Fields.SECRET_FIELDS, secretFields);
		if (secretRefs != null) cell = cell.assoc(Fields.SECRET_REFS, secretRefs);
		if (passedInput != null) cell = cell.assoc(PASSED_INPUT, passedInput);
		if (passedInputRefs != null) cell = cell.assoc(PASSED_INPUT_REFS, passedInputRefs);
		if (passedOutput != null) cell = cell.assoc(PASSED_OUTPUT, passedOutput);
		if (passedOutputRefs != null) cell = cell.assoc(PASSED_OUTPUT_REFS, passedOutputRefs);
		if (outputSchema != null) cell = cell.assoc(OUTPUT_SCHEMA, outputSchema);
		return cell.isEmpty() ? null : cell;
	}

	/**
	 * A job's {@code input} with what is secret in it replaced by {@link Fields#HIDDEN}.
	 * An input that isn't the object it should be is hidden whole, since no field can be told in it.
	 */
	public ACell redactInput(ACell input) {
		if (input != null && !(input instanceof AMap) && (secretFields != null || secretRefs != null)) return Fields.HIDDEN;
		return keepRefs(keepRefs(hidePaths(hideFields(input, secretFields), passedInput), secretRefs), passedInputRefs);
	}

	/** A job's {@code output} with what is secret in it replaced by {@link Fields#HIDDEN}. */
	public ACell redactOutput(ACell output) {
		return keepRefs(keepRefs(hidePaths(hideFields(output, secretFields), passedOutput), secretRefs), passedOutputRefs);
	}

	/** {@code value} with the named fields hidden; as it is when it is not a map, or holds none of them. */
	@SuppressWarnings("unchecked")
	private static ACell hideFields(ACell value, AVector<ACell> names) {
		if (names == null || !(value instanceof AMap)) return value;
		AMap<AString, ACell> map = (AMap<AString, ACell>) value;
		for (ACell name : names) {
			AString field = RT.ensureString(name);
			if (field != null && map.containsKey(field)) map = map.assoc(field, Fields.HIDDEN);
		}
		return map;
	}

	private static ACell hidePaths(ACell value, AVector<ACell> paths) {
		if (paths != null) for (ACell path : paths) value = hide(value, RT.ensureVector(path), 0);
		return value;
	}

	/** {@code value} with what lies at {@code path} from {@code i} on hidden, when there is something there. */
	@SuppressWarnings("unchecked")
	private static ACell hide(ACell value, AVector<ACell> path, long i) {
		if (i == path.count()) return (value == null) ? null : Fields.HIDDEN;
		if (!(value instanceof AMap)) return value;
		AMap<AString, ACell> map = (AMap<AString, ACell>) value;
		AString field = RT.ensureString(path.get(i));
		return (field == null || !map.containsKey(field)) ? value : map.assoc(field, hide(map.get(field), path, i + 1));
	}

	private static ACell keepRefs(ACell value, AVector<ACell> paths) {
		if (paths != null) for (ACell path : paths) value = keepRef(value, RT.ensureVector(path), 0);
		return value;
	}

	/** {@code value} with what lies at {@code path} from {@code i} on hidden, but for references. */
	@SuppressWarnings("unchecked")
	private static ACell keepRef(ACell value, AVector<ACell> path, long i) {
		if (i == path.count()) return (value instanceof AMap) ? hideCredentials((AMap<AString, ACell>) value) : reference(value);
		// Text or a list in place of an object may hold what the object was meant to
		if (!(value instanceof AMap)) return (i > 0) ? reference(value) : value;
		AMap<AString, ACell> map = (AMap<AString, ACell>) value;
		if (EACH.equals(path.get(i))) {
			for (var entry : map.entryVector()) map = map.assoc(entry.getKey(), keepRef(entry.getValue(), path, i + 1));
			return map;
		}
		AString field = RT.ensureString(path.get(i));
		return (field == null || !map.containsKey(field)) ? value : map.assoc(field, keepRef(map.get(field), path, i + 1));
	}

	/** {@code map} with each value whose name says it is a credential hidden, but for references. */
	private static AMap<AString, ACell> hideCredentials(AMap<AString, ACell> map) {
		for (var entry : map.entryVector()) {
			if (Credentials.isNamed(entry.getKey().toString())) map = map.assoc(entry.getKey(), reference(entry.getValue()));
		}
		return map;
	}

	/** {@code value} when it is a reference to a secret, or null; hidden otherwise. */
	private static ACell reference(ACell value) {
		return (value == null || (value instanceof AString text && Credentials.isReference(text.toString()))) ? value : Fields.HIDDEN;
	}

	/**
	 * A job's data with what is secret in its input and output hidden. Every
	 * recorded change is redacted, since an adapter may change a record after
	 * submission.
	 */
	public AMap<AString, ACell> redactJob(AMap<AString, ACell> jobData) {
		if (this == NONE) return jobData;
		AMap<AString, ACell> redacted = jobData;
		ACell input = redacted.get(Fields.INPUT);
		if (input != null) redacted = redacted.assoc(Fields.INPUT, redactInput(input));
		ACell output = redacted.get(Fields.OUTPUT);
		if (output != null) redacted = redacted.assoc(Fields.OUTPUT, redactOutput(output));
		return redacted;
	}
}

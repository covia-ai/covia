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
 * input and output ({@code operation.secretFields}); where the operation runs
 * another that its caller names, or returns another job's output, what is
 * secret there, where it lies in the job's own data ({@link AAdapter#passesOn},
 * {@link AAdapter#returnsOutputOf}); and the schema of the
 * output ({@code operation.output}, when the operator turns
 * {@code outputValidation} on).
 *
 * @param secretFields Names of the fields to hide in both, or null when none
 * @param passedInput Paths to hide in the input as well, each a vector of
 *        field names, empty for the whole input; or null when none
 * @param passedOutput Paths to hide in the output as well, as {@code passedInput} is
 * @param outputSchema The output's JSON Schema, or null when none
 */
public record OutputRules(AVector<ACell> secretFields, AVector<ACell> passedInput, AVector<ACell> passedOutput,
		AMap<AString, ACell> outputSchema) {

	private static final Logger log = LoggerFactory.getLogger(OutputRules.class);

	/** Rules of an operation that declares none of them. */
	public static final OutputRules NONE = new OutputRules(null, null, null, null);

	static final AString OUTPUT_SCHEMA = Strings.intern("outputSchema");
	static final AString PASSED_INPUT = Strings.intern("passedInput");
	static final AString PASSED_OUTPUT = Strings.intern("passedOutput");

	/**
	 * How many operations deep one is followed into those it runs. What is
	 * passed on beyond that is hidden whole, which also ends callables that
	 * lead back to themselves.
	 */
	static final int MAX_DEPTH = 16;

	/** The path of a value itself. */
	private static final AVector<ACell> WHOLE = Vectors.empty();

	/** The rules an operation's metadata declares, without those of any operation it runs; {@link #NONE} for null metadata. */
	public static OutputRules of(AMap<AString, ACell> meta) {
		AVector<ACell> secret = RT.ensureVector(RT.getIn(meta, Fields.OPERATION, Fields.SECRET_FIELDS));
		AMap<AString, ACell> schema = RT.ensureMap(RT.getIn(meta, Fields.OPERATION, Fields.OUTPUT));
		return create(secret, null, null, schema);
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
			return create(own.secretFields, Vectors.of(WHOLE), Vectors.of(WHOLE), own.outputSchema);
		}
		if (passed == null) return create(own.secretFields, null, returned.outputPaths(), own.outputSchema);

		AVector<ACell> at = (passed.field() == null) ? WHOLE : Vectors.of(passed.field());
		// Text in place of an object may hold the object it was meant to be
		if (passed.field() != null && !(input instanceof AMap)) at = WHOLE;
		AMap<AString, ACell> inner = (depth < MAX_DEPTH) ? definition(engine, passed) : null;
		// The call may still run it, as when a gate admits the caller to it, or its definition is fetched
		if (inner == null) return create(own.secretFields, Vectors.of(at), passed.output() ? Vectors.of(WHOLE) : null, own.outputSchema);

		ACell innerInput = JobManager.applyDefaults(inner, (passed.field() == null) ? input : RT.getIn(input, passed.field()));
		OutputRules rules = of(engine, inner, innerInput, passed.ctx(), depth + 1);
		AVector<ACell> hiddenInput = Vectors.empty();
		if (rules.secretFields != null) {
			if (innerInput instanceof AMap) {
				for (ACell name : rules.secretFields) hiddenInput = hiddenInput.conj(at.conj(name));
			} else {
				hiddenInput = hiddenInput.conj(at);
			}
		}
		if (rules.passedInput != null) for (ACell path : rules.passedInput) {
			hiddenInput = hiddenInput.conj(at.concat(RT.ensureVector(path)));
		}
		return create(own.secretFields, hiddenInput, passed.output() ? rules.outputPaths() : null, own.outputSchema);
	}

	/** The paths of all that is hidden in the output. */
	private AVector<ACell> outputPaths() {
		AVector<ACell> paths = (passedOutput == null) ? Vectors.empty() : passedOutput;
		if (secretFields != null) for (ACell name : secretFields) paths = paths.conj(Vectors.of(name));
		return paths;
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
		return create(RT.ensureVector(RT.getIn(cell, Fields.SECRET_FIELDS)), RT.ensureVector(RT.getIn(cell, PASSED_INPUT)),
			RT.ensureVector(RT.getIn(cell, PASSED_OUTPUT)), RT.ensureMap(RT.getIn(cell, OUTPUT_SCHEMA)));
	}

	private static OutputRules create(AVector<ACell> secret, AVector<ACell> passedInput, AVector<ACell> passedOutput,
			AMap<AString, ACell> schema) {
		if (secret != null && secret.isEmpty()) secret = null;
		if (passedInput != null && passedInput.isEmpty()) passedInput = null;
		if (passedOutput != null && passedOutput.isEmpty()) passedOutput = null;
		if (schema != null && schema.isEmpty()) schema = null;
		return (secret == null && passedInput == null && passedOutput == null && schema == null) ? NONE
			: new OutputRules(secret, passedInput, passedOutput, schema);
	}

	/** The rules as an entry keeps them, or null when there are none. */
	public AMap<AString, ACell> toCell() {
		AMap<AString, ACell> cell = Maps.empty();
		if (secretFields != null) cell = cell.assoc(Fields.SECRET_FIELDS, secretFields);
		if (passedInput != null) cell = cell.assoc(PASSED_INPUT, passedInput);
		if (passedOutput != null) cell = cell.assoc(PASSED_OUTPUT, passedOutput);
		if (outputSchema != null) cell = cell.assoc(OUTPUT_SCHEMA, outputSchema);
		return cell.isEmpty() ? null : cell;
	}

	/** A job's {@code input} with what is secret in it replaced by {@link Fields#HIDDEN}. */
	public ACell redactInput(ACell input) {
		return hidePaths(hideFields(input, secretFields), passedInput);
	}

	/** A job's {@code output} with what is secret in it replaced by {@link Fields#HIDDEN}. */
	public ACell redactOutput(ACell output) {
		return hidePaths(hideFields(output, secretFields), passedOutput);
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

	/**
	 * A job's data with what is secret in its input and output hidden. Every
	 * recorded change is redacted, since an adapter may change a record after
	 * submission.
	 */
	public AMap<AString, ACell> redactJob(AMap<AString, ACell> jobData) {
		if (secretFields == null && passedInput == null && passedOutput == null) return jobData;
		AMap<AString, ACell> redacted = jobData;
		ACell input = redacted.get(Fields.INPUT);
		if (input != null) redacted = redacted.assoc(Fields.INPUT, redactInput(input));
		ACell output = redacted.get(Fields.OUTPUT);
		if (output != null) redacted = redacted.assoc(Fields.OUTPUT, redactOutput(output));
		return redacted;
	}
}

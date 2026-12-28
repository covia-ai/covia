package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.str;

import java.util.ArrayList;
import java.util.List;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.ParserException;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;
import org.yaml.snakeyaml.scanner.ScannerException;

import com.google.gson.Gson;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Strings;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.exception.InvalidInputException;

/**
 * Reads the objects an agent asks to apply. A manifest may be YAML or JSON
 * text holding one or many documents, an object, an array of objects, or a
 * {@code List} kind with {@code items}; an object read back with
 * {@code kubernetes:get} may be applied again as it is, since what the server
 * owns ({@code status}, {@code resourceVersion}, {@code managedFields} and the
 * like) is taken out before it is sent.
 */
final class Manifests {
	private Manifests() {}

	public static final String MANIFEST_REQUIRED = "manifest is required: the object(s) to apply, as YAML or JSON text, an object, or an array of objects";
	public static final String NOT_MANIFEST = "manifest must be YAML or JSON text, an object, or an array of objects";
	public static final String EMPTY = "manifest holds no objects";
	/** Stands for a problem that is told only by its place. */
	static final String UNREADABLE = "an unknown alias or a value that cannot be read";
	public static final String BAD_YAML = "manifest is not valid YAML or JSON: %s";
	public static final String NOT_OBJECT = "%s is not an object";
	public static final String MISSING_FIELD = "%s has no %s";
	public static final String GENERATE_NAME = "%s has generateName but no name; apply needs a fixed metadata.name";
	public static final String TOO_MANY = "manifest holds %d objects; apply takes at most %d at a time";

	/** Most objects one apply call takes. */
	static final int MAX_OBJECTS = 100;

	/** YAML 1.1 as Kubernetes reads it, but with timestamps left as text, as they are in JSON. */
	private static final class KubeResolver extends Resolver {
		@Override
		protected void addImplicitResolvers() {
			addImplicitResolver(Tag.BOOL, BOOL, "yYnNtTfFoO");
			addImplicitResolver(Tag.INT, INT, "-+0123456789");
			addImplicitResolver(Tag.FLOAT, FLOAT, "-+0123456789.");
			addImplicitResolver(Tag.MERGE, MERGE, "<");
			addImplicitResolver(Tag.NULL, NULL, "~nN\0");
			addImplicitResolver(Tag.NULL, EMPTY, null);
			addImplicitResolver(Tag.YAML, YAML, "!&*");
		}
	}

	private static final Gson GSON = new Gson();

	/**
	 * The objects in a manifest, Namespaces and CustomResourceDefinitions
	 * first (so the rest can land in them), otherwise in the order given.
	 *
	 * @throws InvalidInputException naming the document and what it lacks
	 */
	static List<AMap<AString, ACell>> read(ACell manifest) {
		if (manifest == null) throw new InvalidInputException(MANIFEST_REQUIRED);
		List<ACell> docs = new ArrayList<>();
		if (manifest instanceof AString text) {
			docs.addAll(parseText(text.toString()));
		} else if (manifest instanceof AVector<?> v) {
			for (long i = 0; i < v.count(); i++) {
				ACell item = v.get(i);
				if (item instanceof AString s) docs.addAll(parseText(s.toString()));
				else docs.add(item);
			}
		} else if (manifest instanceof AMap<?, ?>) {
			docs.add(manifest);
		} else {
			throw new InvalidInputException(NOT_MANIFEST);
		}
		List<AMap<AString, ACell>> objects = new ArrayList<>();
		for (ACell doc : docs) expand(doc, objects);
		if (objects.isEmpty()) throw new InvalidInputException(EMPTY);
		if (objects.size() > MAX_OBJECTS) throw new InvalidInputException(TOO_MANY.formatted(objects.size(), MAX_OBJECTS));
		for (int i = 0; i < objects.size(); i++) check(objects.get(i), label(i, objects.size(), objects.get(i)));
		List<AMap<AString, ACell>> ordered = new ArrayList<>();
		for (AMap<AString, ACell> o : objects) if ("Namespace".equals(kindOf(o))) ordered.add(o);
		for (AMap<AString, ACell> o : objects) if ("CustomResourceDefinition".equals(kindOf(o))) ordered.add(o);
		for (AMap<AString, ACell> o : objects) {
			String k = kindOf(o);
			if (!"Namespace".equals(k) && !"CustomResourceDefinition".equals(k)) ordered.add(o);
		}
		return ordered;
	}

	/** Parses YAML or JSON text of one or many documents, skipping empty ones. */
	static List<ACell> parseText(String text) {
		LoaderOptions options = new LoaderOptions();
		options.setAllowDuplicateKeys(false);
		options.setMaxAliasesForCollections(50);
		DumperOptions dump = new DumperOptions();
		Yaml yaml = new Yaml(new SafeConstructor(options), new Representer(dump), dump, options, new KubeResolver());
		List<ACell> out = new ArrayList<>();
		try {
			for (Object doc : yaml.loadAll(text)) {
				if (doc != null) out.add(JSON.parse(GSON.toJson(doc)));
			}
		} catch (YAMLException e) {
			throw new InvalidInputException(BAD_YAML.formatted(oneLine(problem(e))), e);
		}
		return out;
	}

	/** What is wrong and where, without the text around it, which may be a secret value. */
	private static String problem(YAMLException e) {
		if (!(e instanceof MarkedYAMLException marked)) return e.getMessage();
		// The others may name a value
		String what = (e instanceof ScannerException || e instanceof ParserException || e instanceof DuplicateKeyException)
			? marked.getProblem() : UNREADABLE;
		Mark at = marked.getProblemMark();
		return (at == null) ? what : what + " (line " + (at.getLine() + 1) + ", column " + (at.getColumn() + 1) + ")";
	}

	private static String oneLine(String message) {
		if (message == null) return "unreadable input";
		String flat = message.replaceAll("\\s+", " ").trim();
		return flat.length() > 300 ? flat.substring(0, 300) + "…" : flat;
	}

	private static void expand(ACell doc, List<AMap<AString, ACell>> out) {
		AMap<AString, ACell> map = RT.castMap(doc);
		if (map == null) throw new InvalidInputException(NOT_OBJECT.formatted("manifest document " + (out.size() + 1)));
		String kind = kindOf(map);
		AVector<ACell> items = RT.ensureVector(map.get(KubeFields.ITEMS));
		if (kind != null && kind.endsWith("List") && items != null) {
			for (long i = 0; i < items.count(); i++) expand(items.get(i), out);
			return;
		}
		out.add(map);
	}

	private static String label(int index, int total, AMap<AString, ACell> o) {
		String kind = kindOf(o);
		String name = KubeObject.name(o);
		String base = total == 1 ? "the manifest" : "manifest object " + (index + 1);
		if (kind != null && name != null) return base + " (" + kind + " \"" + name + "\")";
		if (kind != null) return base + " (" + kind + ")";
		return base;
	}

	private static void check(AMap<AString, ACell> o, String label) {
		if (str(o, "apiVersion") == null) throw new InvalidInputException(MISSING_FIELD.formatted(label, "apiVersion"));
		if (kindOf(o) == null) throw new InvalidInputException(MISSING_FIELD.formatted(label, "kind"));
		if (KubeObject.name(o) == null) {
			if (str(o, "metadata", "generateName") != null) {
				throw new InvalidInputException(GENERATE_NAME.formatted(label));
			}
			throw new InvalidInputException(MISSING_FIELD.formatted(label, "metadata.name"));
		}
	}

	static String kindOf(AMap<AString, ACell> o) {
		return str(o, "kind");
	}

	/**
	 * The object as server-side apply takes it: in {@code namespace} (null for
	 * a cluster-wide kind), without the fields the server owns.
	 */
	static AMap<AString, ACell> forApply(AMap<AString, ACell> o, String namespace) {
		AMap<AString, ACell> meta = RT.castMap(o.get(KubeFields.METADATA));
		meta = meta.dissoc(KubeFields.MANAGED_FIELDS).dissoc(KubeFields.RESOURCE_VERSION).dissoc(KubeFields.UID)
			.dissoc(KubeFields.CREATION_TIMESTAMP).dissoc(KubeFields.GENERATION).dissoc(KubeFields.SELF_LINK);
		meta = namespace == null ? meta.dissoc(KubeFields.NAMESPACE)
			: meta.assoc(KubeFields.NAMESPACE, Strings.create(namespace));
		AMap<AString, ACell> annotations = RT.castMap(meta.get(KubeFields.ANNOTATIONS));
		if (annotations != null && annotations.containsKey(KubeFields.LAST_APPLIED)) {
			annotations = annotations.dissoc(KubeFields.LAST_APPLIED);
			meta = annotations.isEmpty() ? meta.dissoc(KubeFields.ANNOTATIONS) : meta.assoc(KubeFields.ANNOTATIONS, annotations);
		}
		return o.assoc(KubeFields.METADATA, meta).dissoc(KubeFields.STATUS);
	}
}

package covia.adapter.kubernetes;

import static covia.adapter.kubernetes.KubeObject.list;
import static covia.adapter.kubernetes.KubeObject.num;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;

/**
 * Kubernetes objects as an agent reads them: without the bookkeeping the
 * server keeps on every object, Secret values hidden, and lists as the
 * compact table kubectl prints.
 */
final class Views {
	private Views() {}

	/** What a Secret value shows instead of itself; its size follows. */
	public static final String HIDDEN = "(hidden, %d bytes)";

	static final AString NAMESPACE_COLUMN = Strings.intern("Namespace");
	static final AString NAME_COLUMN = Strings.intern("Name");
	static final AString CREATED_COLUMN = Strings.intern("Created");

	/**
	 * An object as {@code get} and {@code apply} return it: without
	 * {@code metadata.managedFields} and kubectl's last-applied copy, and with
	 * a Secret's values replaced by their sizes, so a model never sees them.
	 */
	static AMap<AString, ACell> clean(AMap<AString, ACell> object) {
		AMap<AString, ACell> out = object;
		AMap<AString, ACell> meta = RT.castMap(out.get(KubeFields.METADATA));
		if (meta != null) {
			meta = meta.dissoc(KubeFields.MANAGED_FIELDS);
			AMap<AString, ACell> annotations = RT.castMap(meta.get(KubeFields.ANNOTATIONS));
			if (annotations != null && annotations.containsKey(KubeFields.LAST_APPLIED)) {
				annotations = annotations.dissoc(KubeFields.LAST_APPLIED);
				meta = annotations.isEmpty() ? meta.dissoc(KubeFields.ANNOTATIONS) : meta.assoc(KubeFields.ANNOTATIONS, annotations);
			}
			out = out.assoc(KubeFields.METADATA, meta);
		}
		if ("Secret".equals(Manifests.kindOf(out))) {
			out = hideValues(out, KubeFields.DATA, true);
			out = hideValues(out, KubeFields.STRING_DATA, false);
		}
		return out;
	}

	private static AMap<AString, ACell> hideValues(AMap<AString, ACell> secret, AString field, boolean base64) {
		// Absent stays absent: RT.castMap would make an empty map of it
		if (!(secret.get(field) instanceof AMap<?, ?>)) return secret;
		AMap<AString, ACell> values = RT.castMap(secret.get(field));
		AMap<AString, ACell> hidden = Maps.empty();
		for (long i = 0; i < values.count(); i++) {
			var e = values.entryAt(i);
			String v = e.getValue() instanceof AString s ? s.toString() : "";
			int size = base64 ? decodedSize(v) : v.getBytes(StandardCharsets.UTF_8).length;
			hidden = hidden.assoc(e.getKey(), Strings.create(HIDDEN.formatted(size)));
		}
		return secret.assoc(field, hidden);
	}

	private static int decodedSize(String base64) {
		int len = base64.length();
		int padding = base64.endsWith("==") ? 2 : base64.endsWith("=") ? 1 : 0;
		return Math.max(0, len * 3 / 4 - padding);
	}

	/**
	 * The server's table for a list ({@code as=Table}): the columns kubectl
	 * shows by default, a leading Namespace column when the list spans
	 * namespaces, and one row of cells per object.
	 */
	static Table table(ACell serverTable, boolean withNamespace) {
		AVector<ACell> defs = list(serverTable, "columnDefinitions");
		List<Integer> shown = new ArrayList<>();
		AVector<ACell> columns = Vectors.empty();
		if (withNamespace) columns = columns.conj(NAMESPACE_COLUMN);
		for (int i = 0; i < defs.count(); i++) {
			if (num(defs.get(i), 0, "priority") > 0) continue;
			shown.add(i);
			columns = columns.conj(RT.getIn(defs.get(i), KubeFields.NAME));
		}
		AVector<ACell> rows = Vectors.empty();
		for (ACell row : list(serverTable, "rows")) {
			AVector<ACell> cells = list(row, "cells");
			AVector<ACell> out = Vectors.empty();
			if (withNamespace) out = out.conj(RT.getIn(row, KubeFields.OBJECT, KubeFields.METADATA, KubeFields.NAMESPACE));
			for (int i : shown) out = out.conj(i < cells.count() ? cells.get(i) : null);
			rows = rows.conj(out);
		}
		return new Table(columns, rows);
	}

	/** A table for a server that answered with a plain list: name, namespace and creation time. */
	static Table fromList(ACell list, boolean withNamespace) {
		AVector<ACell> columns = withNamespace
			? Vectors.of(NAMESPACE_COLUMN, NAME_COLUMN, CREATED_COLUMN)
			: Vectors.of(NAME_COLUMN, CREATED_COLUMN);
		AVector<ACell> rows = Vectors.empty();
		for (ACell item : list(list, "items")) {
			ACell meta = RT.getIn(item, KubeFields.METADATA);
			AVector<ACell> row = Vectors.empty();
			if (withNamespace) row = row.conj(RT.getIn(meta, KubeFields.NAMESPACE));
			row = row.conj(RT.getIn(meta, KubeFields.NAME)).conj(RT.getIn(meta, KubeFields.CREATION_TIMESTAMP));
			rows = rows.conj(row);
		}
		return new Table(columns, rows);
	}

	/** Column names and rows of cells. */
	record Table(AVector<ACell> columns, AVector<ACell> rows) {
		Table plus(Table more) {
			return new Table(columns, rows.concat(more.rows));
		}
	}
}

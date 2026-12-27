package covia.adapter.git;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import org.eclipse.jgit.errors.CorruptObjectException;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;

import convex.core.data.ABlob;
import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.Blob;

import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;

/**
 * One Git object as the lattice keeps it: {@code [type size data]}, with
 * {@code data} compressed when that makes it smaller, which its being shorter
 * than {@code size} shows. Its key is its Git id, the hash of its content.
 */
final class GitObject {
	private GitObject() {}

	static Blob key(AnyObjectId id) {
		byte[] raw = new byte[Constants.OBJECT_ID_LENGTH];
		id.copyRawTo(raw, 0);
		return Blob.wrap(raw);
	}

	static AVector<ACell> encode(int type, byte[] content) {
		byte[] data = deflate(content);
		return Vectors.of(CVMLong.create(type), CVMLong.create(content.length),
			Blob.wrap(data != null ? data : content).toCanonical());
	}

	static int type(AVector<ACell> object) {
		return (int) RT.ensureLong(object.get(0)).longValue();
	}

	static long size(AVector<ACell> object) {
		return RT.ensureLong(object.get(1)).longValue();
	}

	/** The bytes the object takes up in the store. */
	static long stored(AVector<ACell> object) {
		return ((ABlob) object.get(2)).count();
	}

	static byte[] content(AVector<ACell> object) throws IOException {
		byte[] data = ((ABlob) object.get(2)).getBytes();
		long size = size(object);
		return (data.length < size) ? inflate(data, (int) size) : data;
	}

	/** The content compressed, or null when that saves nothing. */
	private static byte[] deflate(byte[] content) {
		if (content.length == 0) return null;
		Deflater deflater = new Deflater();
		try {
			deflater.setInput(content);
			deflater.finish();
			// One byte short of the content: a result that does not fit is not worth keeping
			byte[] out = new byte[content.length - 1];
			int n = deflater.deflate(out);
			return deflater.finished() ? java.util.Arrays.copyOf(out, n) : null;
		} finally {
			deflater.end();
		}
	}

	private static byte[] inflate(byte[] data, int size) throws IOException {
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(data);
			byte[] out = new byte[size];
			int n = 0;
			while (n < size) {
				int got = inflater.inflate(out, n, size - n);
				if (got == 0) break;
				n += got;
			}
			if (n < size) throw new CorruptObjectException("Truncated Git object");
			return out;
		} catch (DataFormatException e) {
			throw new CorruptObjectException("Damaged Git object", e);
		} finally {
			inflater.end();
		}
	}

	/**
	 * Every object reachable from {@code roots} that {@code lookup} finds. One it
	 * does not find is left out, with what only it leads to.
	 */
	static Set<ObjectId> reachable(Iterable<ObjectId> roots, Function<ObjectId, AVector<ACell>> lookup) throws IOException {
		Set<ObjectId> found = new HashSet<>();
		ArrayDeque<ObjectId> next = new ArrayDeque<>();
		for (ObjectId root : roots) next.add(root);
		while (!next.isEmpty()) {
			ObjectId id = next.pop();
			if (found.contains(id)) continue;
			AVector<ACell> object = lookup.apply(id);
			if (object == null) continue;
			found.add(id);
			next.addAll(references(object));
		}
		return found;
	}

	/** The objects an object names: a commit's tree and parents, a tree's entries, a tag's target. */
	static List<ObjectId> references(AVector<ACell> object) throws IOException {
		List<ObjectId> ids = new ArrayList<>();
		switch (type(object)) {
			case Constants.OBJ_COMMIT -> {
				RevCommit commit = RevCommit.parse(content(object));
				ids.add(commit.getTree().getId());
				for (RevCommit parent : commit.getParents()) ids.add(parent.getId());
			}
			case Constants.OBJ_TREE -> {
				CanonicalTreeParser tree = new CanonicalTreeParser();
				tree.reset(content(object));
				for (; !tree.eof(); tree.next()) {
					// A submodule's commit belongs to another repository
					if (!FileMode.GITLINK.equals(tree.getEntryRawMode())) ids.add(tree.getEntryObjectId());
				}
			}
			case Constants.OBJ_TAG -> ids.add(RevTag.parse(content(object)).getObject().getId());
			default -> { }
		}
		return ids;
	}
}

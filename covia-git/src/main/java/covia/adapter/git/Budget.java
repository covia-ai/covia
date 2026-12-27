package covia.adapter.git;

import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.TreeFilter;

import covia.exception.InvalidInputException;

/** Counts what one operation visits, and ends it at the limits on entries and depth. Not thread-safe. */
final class Budget extends TreeFilter {

	/** Refusal of an operation that visits too much, before the limit. */
	static final String TOO_MANY_ENTRIES = "This would look at more files and folders than one Git operation may on this venue; "
		+ "name a path to narrow it. The limit is ";

	/** Refusal of a path with too many folders, before the limit. */
	static final String TOO_DEEP = "A path has more folders than Git operations allow on this venue. The limit is ";

	private final GitLimits limits;
	private long visited;

	Budget(GitLimits limits) {
		this.limits = limits;
	}

	void visit(int depth) {
		requireDepth(depth, limits);
		if (++visited > limits.entries()) throw new InvalidInputException(TOO_MANY_ENTRIES + limits.entries());
	}

	static void requireDepth(long depth, GitLimits limits) {
		if (depth > limits.depth()) throw new InvalidInputException(TOO_DEEP + limits.depth());
	}

	/** Lets every entry through, once counted, so it can sit on a tree walk that JGit runs. */
	@Override public boolean include(TreeWalk walk) {
		visit(walk.getDepth());
		return true;
	}

	@Override public boolean shouldBeRecursive() {
		return false;
	}

	/** The same budget: a filter's copies count together. */
	@Override public TreeFilter clone() {
		return this;
	}
}

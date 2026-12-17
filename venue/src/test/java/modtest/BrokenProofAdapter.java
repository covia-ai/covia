package modtest;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import covia.adapter.AAdapter;
import covia.venue.RequestContext;
import covia.venue.auth.VenueProofMethods;

/**
 * A module adapter whose venue-proof declaration is invalid, so registering
 * it stops a launch: packaged into a jar at test runtime by
 * {@link covia.venue.ModuleLoaderTest}, it registers after the built-ins.
 */
public class BrokenProofAdapter extends AAdapter implements VenueProofMethods {

	@Override
	public String getName() {
		return "brokenproof";
	}

	@Override
	public String getDescription() {
		return "Module adapter with an invalid venue-proof declaration";
	}

	@Override
	public Map<AString, Method> venueProofMethods() {
		return null;
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		return CompletableFuture.completedFuture(input);
	}
}

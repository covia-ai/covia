package covia.adapter;

import convex.core.data.AString;
import convex.core.data.Blob;
import convex.p2p.P2PNode;
import convex.social.SignedSocialEvent;
import convex.social.SocialUser;
import covia.exception.InvalidInputException;
import covia.exception.UnavailableException;
import covia.venue.AdapterState;

/**
 * Trusted, in-process access to a venue-wide public node as one hosted user.
 * Discard this and all borrowed views on sign-out or adapter restart. The node
 * is owned by P2PAdapter. Neither the node nor its users are security wrappers.
 */
public final class SocialPeer {
	private static final String EXPIRED = "The public Social session ended. Reopen it on the current node";
	private static final String BAD_NAME = "Public room creation requires a valid name";
	private static final String NO_ROOM = "Join the public room and receive its opening event before posting";
	private static final String BAD_POST = "Public room posts require valid text and an optional reply to a post in that room";

	private final SocialAdapter social;
	private final AdapterState account;
	private final P2PAdapter p2p;
	private final P2PNode node;
	private final SocialUser self;

	SocialPeer(SocialAdapter social, AdapterState account, P2PAdapter p2p, P2PNode node, AString did) {
		this.social = social;
		this.account = account;
		this.p2p = p2p;
		this.node = node;
		this.self = node.social(did, social.engine.getKeyPair()).user(did);
	}

	public P2PNode node() {
		account.requireCurrentUser();
		if (social.engine.getAdapter(SocialAdapter.NAME) != social || p2p.node() != node || !node.isRunning()) {
			throw new UnavailableException(EXPIRED);
		}
		return node;
	}

	public AString did() { return self.getOwnerDID(); }

	public SocialUser self() {
		node();
		return self;
	}

	/** Opens and joins a public room. Call sync after editing. */
	public Blob createRoom(String name) {
		if (name == null || name.isBlank()) throw new InvalidInputException(BAD_NAME);
		try {
			return node().createRoom(did(), social.engine.getKeyPair(), name).roomID();
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(BAD_NAME, e);
		}
	}

	/** Signs a public text post or reply as this exact DID. Call sync after editing. */
	public void post(Blob room, String text, Blob replyTo) {
		var current = node();
		if (!SignedSocialEvent.validID(room) || !current.joinedRooms().contains(room)) throw new InvalidInputException(NO_ROOM);
		var target = current.rooms().room(room);
		if (target == null) throw new UnavailableException(NO_ROOM);
		if (text == null || text.isBlank() || (replyTo != null && (!SignedSocialEvent.validID(replyTo)
				|| target.get(replyTo) == null))) throw new InvalidInputException(BAD_POST);
		try {
			target.post(did(), social.engine.getKeyPair()::signData, text, replyTo);
		} catch (IllegalArgumentException e) {
			throw new InvalidInputException(BAD_POST, e);
		}
	}

	/** Publishes pending changes and flushes the venue's public snapshot.
	 * Delivery to any particular peer is asynchronous. */
	public void sync() {
		p2p.syncSocial(node());
	}
}

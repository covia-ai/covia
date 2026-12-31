package covia.adapter;

import convex.core.crypto.AKeyPair;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.lattice.cursor.MissingValueException;
import convex.p2p.P2PNode;
import convex.p2p.SocialDirectory;
import convex.social.Room;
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

	/** Whether this user has opted into this node's signed public directory. */
	public boolean listed() {
		return SocialDirectory.isListed(self().profile(), social.engine.getAccountKey());
	}

	/** Change only the current user's listing. Includes sync, so call off the UI thread. */
	public void setListed(boolean listed) {
		p2p.setListed(this, listed);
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
		post(joined(node(), room), did(), social.engine.getKeyPair(), text, replyTo);
	}

	static Room joined(P2PNode current, Blob room) {
		if (!SignedSocialEvent.validID(room) || !current.joinedRooms().contains(room)) throw new InvalidInputException(NO_ROOM);
		var target = current.rooms().room(room);
		if (target == null) throw new UnavailableException(NO_ROOM);
		return target;
	}

	static Room.Post post(Room target, AString actor, AKeyPair key, String text, Blob replyTo) {
		if (text == null || text.isBlank() || (replyTo != null && !SignedSocialEvent.validID(replyTo))) {
			throw new InvalidInputException(BAD_POST);
		}
		try {
			// A bare Room.post can initialise a missing record. Claim an existing
			// record through signing so a simultaneous leave cannot recreate it.
			return target.exclusive().transact(room -> {
				if (replyTo != null && room.get(replyTo) == null) throw new InvalidInputException(BAD_POST);
				return room.get(room.post(actor, key::signData, text, replyTo));
			});
		} catch (MissingValueException e) {
			throw new UnavailableException(NO_ROOM, e);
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

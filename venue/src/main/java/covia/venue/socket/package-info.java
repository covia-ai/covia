/**
 * WebSockets for the venue's adapters and for applications that embed it.
 * {@link covia.venue.socket.SocketConnection} is one open socket;
 * {@link covia.venue.socket.SocketClient} keeps one open, reconnecting when it
 * ends. Neither checks whether a caller may reach the address: that is the
 * caller's to settle before it opens one. A WebSocket the venue serves is an
 * ordinary route (EMBEDDING.md, Routes), whose sockets
 * {@link covia.venue.socket.SocketConnection#serve} can keep in the same way.
 */
package covia.venue.socket;

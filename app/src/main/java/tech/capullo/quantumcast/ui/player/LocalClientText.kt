package tech.capullo.quantumcast.ui.player

import tech.capullo.audio.snapcast.Snapclient.ConnectionState
import tech.capullo.audio.ui.DeviceSilenceText

/**
 * What the player screen and the bar on Home say about this phone's own Snapcast client: the part
 * of a broadcast, or of a station this phone joined, that is heard here. The broadcast and the
 * station go on without it, so a client that is stopped or cut off is otherwise a silent phone
 * under a button that shows Pause.
 */
internal object LocalClientText {
    /** Another app took the audio focus, and the focus rule stopped the local client for it. */
    const val OTHER_APP = "Silent on this device: another app is playing"

    /** A broadcaster's own client lost the link to its own server. It dials again by itself. */
    const val RECONNECTING = "Reconnecting this device to the broadcast…"

    /**
     * The title of a phone that joined [host]. The words are CapulloTube's (`ListeningBar`).
     * With no client ([client] is null: silent here, or stopped for another app) the join still
     * stands, and [silentLine] says why nothing is heard.
     */
    fun joinTitle(host: String, client: ConnectionState?): String = when (client) {
        ConnectionState.STARTING -> "Connecting to $host…"
        ConnectionState.ERROR -> "Can't reach $host"
        ConnectionState.CONNECTED, null -> "Listening to $host"
    }

    /**
     * Why this phone is silent while the station plays, or null. [joinedHost] is empty on a
     * broadcaster.
     *
     * The earphones rule comes first: it stops the client and gives up the focus, so an app that
     * plays afterwards is not the reason. A paused station needs no reason. A broadcaster's
     * client in STARTING is no line, because every start passes through it for about a second.
     * A joined phone's failed client is in its title ([joinTitle]).
     */
    fun silentLine(state: PlayerState, joinedHost: String): String? = when {
        state.silence.silentHere -> DeviceSilenceText.silentLine(state.silence.cause)
        !state.isPlaying -> null
        state.focusLost -> OTHER_APP
        joinedHost.isEmpty() && state.localClient == ConnectionState.ERROR -> RECONNECTING
        else -> null
    }

    /**
     * The line of the bar on Home. The bar has no title, so a joined phone's client that is
     * connecting or has failed goes here, after the reasons of [silentLine].
     */
    fun barLine(state: PlayerState, joinedHost: String): String? {
        silentLine(state, joinedHost)?.let { return it }
        val pending = state.localClient == ConnectionState.STARTING ||
            state.localClient == ConnectionState.ERROR
        return if (joinedHost.isNotEmpty() && pending) joinTitle(joinedHost, state.localClient) else null
    }
}

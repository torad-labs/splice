// How `splice desktop on --door` reads the address of another machine's door, as `splice remote add` reads a server's:
// over http when it names no scheme, on the share port when it names none over http, at `/door`; and refused when it
// names anything past the door.
package splice.share.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import splice.share.client.ShareAddress

class ShareAddressTest {
    @ParameterizedTest
    @CsvSource(
        "devbox.lan,                         http://devbox.lan:3097/door",
        "devbox.lan:4000,                    http://devbox.lan:4000/door",
        "http://devbox.lan,                  http://devbox.lan:3097/door",
        "http://devbox.lan:3097,             http://devbox.lan:3097/door",
        "http://devbox.lan:3097/,            http://devbox.lan:3097/door",
        "http://devbox.lan:3097/door,        http://devbox.lan:3097/door",
        "devbox.lan/door/,                   http://devbox.lan:3097/door",
        "' 100.64.0.7 ',                     http://100.64.0.7:3097/door",
        "HTTP://devbox.lan,                  http://devbox.lan:3097/door",
        "http://devbox.lan:,                 http://devbox.lan:3097/door",
        "http://[fd00::7]:,                  http://[fd00::7]:3097/door",
        "https://devbox.example,             https://devbox.example/door",
    )
    fun `an address names the door of the machine it names, on the share port where it names none`(
        typed: String,
        door: String,
    ) {
        assertEquals(door, ShareAddress().door(typed))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "http://devbox.lan:3097/claude",
            "http://devbox.lan:3097/door/v1/messages",
            "http://devbox.lan:3097/door?x=1",
            "http://devbox.lan:3097#door",
            "http://devbox lan",
            "http://",
            "http:///",
        ],
    )
    fun `an address that names more than a machine or its door names no door`(typed: String) {
        assertNull(ShareAddress().door(typed))
    }
}

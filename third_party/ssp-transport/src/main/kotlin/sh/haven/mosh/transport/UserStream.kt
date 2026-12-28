package sh.haven.mosh.transport

import com.google.protobuf.ByteString
import sh.haven.mosh.proto.Userinput

/**
 * Client-side state for the State Synchronization Protocol.
 *
 * Accumulates user input (keystrokes and resize events) and computes
 * diffs between state versions. Each action increments the state number.
 */
class UserStream {
    private sealed class Action {
        data class Keystroke(val key: ByteArray) : Action()
        data class Resize(val width: Int, val height: Int) : Action()
    }

    private val actions = ArrayDeque<Action>()
    private var baseNum = 0L

    val size: Long
        get() = synchronized(this) { baseNum + actions.size.toLong() }

    fun pushKeystroke(bytes: ByteArray) {
        synchronized(this) {
            // Each byte is a separate UserEvent, matching mosh's C++ client behavior
            for (b in bytes) {
                actions.addLast(Action.Keystroke(byteArrayOf(b)))
            }
        }
    }

    fun pushResize(width: Int, height: Int) {
        synchronized(this) {
            actions.addLast(Action.Resize(width, height))
        }
    }

    fun pruneAcked(ackedNum: Long) {
        synchronized(this) {
            val drop = (ackedNum - baseNum).coerceIn(0L, actions.size.toLong()).toInt()
            repeat(drop) { actions.removeFirst() }
            baseNum += drop.toLong()
        }
    }

    /**
     * Compute serialized UserMessage diff from state [oldNum] to current state.
     */
    fun diffFrom(oldNum: Long): ByteArray {
        synchronized(this) {
            val fromIdx = (oldNum - baseNum).coerceIn(0L, actions.size.toLong()).toInt()
            val newActions = if (fromIdx < actions.size) {
                actions.drop(fromIdx)
            } else {
                emptyList()
            }

            val msg = Userinput.UserMessage.newBuilder()
            var i = 0
            while (i < newActions.size) {
                val action = newActions[i]
                val inst = Userinput.Instruction.newBuilder()
                when (action) {
                    is Action.Keystroke -> {
                        val buf = java.io.ByteArrayOutputStream()
                        var j = i
                        while (j < newActions.size && newActions[j] is Action.Keystroke) {
                            buf.write((newActions[j] as Action.Keystroke).key)
                            j++
                        }
                        val ks = Userinput.Keystroke.newBuilder()
                            .setKeys(ByteString.copyFrom(buf.toByteArray()))
                            .build()
                        inst.setExtension(Userinput.keystroke, ks)
                        i = j
                    }
                    is Action.Resize -> {
                        val rs = Userinput.ResizeMessage.newBuilder()
                            .setWidth(action.width)
                            .setHeight(action.height)
                            .build()
                        inst.setExtension(Userinput.resize, rs)
                        i++
                    }
                }
                msg.addInstruction(inst.build())
            }
            return msg.build().toByteArray()
        }
    }
}

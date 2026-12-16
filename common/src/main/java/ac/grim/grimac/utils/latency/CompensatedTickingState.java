package ac.grim.grimac.utils.latency;

import ac.grim.grimac.checks.GrimProcessor;
import ac.grim.grimac.checks.type.PacketReceiveListener;
import ac.grim.grimac.checks.type.PreViaPacketSendListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.math.GrimMath;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTickingState;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTickingStep;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;

// see https://github.com/GrimAnticheat/Grim/issues/2609
public class CompensatedTickingState extends GrimProcessor implements PreViaPacketSendListener, PacketReceiveListener {
    private static final long DEFAULT_NANOS_PER_TICK = 50_000_000L;
    private static final double NANOS_PER_SECOND = 1_000_000_000L;

    // Every state the client could be on, oldest first
    private final ArrayList<ClientTickingState> possibleTickingStates = new ArrayList<>();
    // Every /tick step the client could still be running, oldest first
    private final ArrayList<ClientStep> possibleSteps = new ArrayList<>();

    private int tick;
    private long minNanosPerTick = DEFAULT_NANOS_PER_TICK;
    private long maxNanosPerTick = DEFAULT_NANOS_PER_TICK;

    public CompensatedTickingState(@NotNull GrimPlayer player) {
        super(player);
        possibleTickingStates.add(new ClientTickingState(DEFAULT_NANOS_PER_TICK, false));
    }

    @Override
    public void onPreViaPacketSend(@NotNull PacketSendEvent event) {
        // A respawn gives the client a new level, and with it a new TickRateManager: the normal rate, not frozen, no
        // steps. The server sends its state again right behind it, the rate and the frozen flag in one packet
        if (event.getPacketType() == PacketType.Play.Server.RESPAWN) {
            ClientTickingState state = new ClientTickingState(DEFAULT_NANOS_PER_TICK, false);
            ClientStep step = new ClientStep(0);
            player.addRealTimeTaskNow(() -> {
                possibleTickingStates.add(state);
                possibleSteps.add(step);
                updateLimits();
            });
            player.addRealTimeTaskNext(() -> {
                state.receivedTick = tick;
                step.receivedTick = tick;
            });
            return;
        }

        if (event.getPacketType() == PacketType.Play.Server.TICKING_STEP) {
            ClientStep step = new ClientStep(new WrapperPlayServerTickingStep(event).getTickSteps());
            player.addRealTimeTaskNow(() -> {
                possibleSteps.add(step);
                updateLimits();
            });
            player.addRealTimeTaskNext(() -> step.receivedTick = tick);
            return;
        }

        if (event.getPacketType() != PacketType.Play.Server.TICKING_STATE) return;

        WrapperPlayServerTickingState packet = new WrapperPlayServerTickingState(event);

        float tickRate = GrimMath.clamp(packet.getTickRate(), 1f, 20f);
        ClientTickingState state = new ClientTickingState((long) (NANOS_PER_SECOND / tickRate), packet.isFrozen());
        player.addRealTimeTaskNow(() -> {
            possibleTickingStates.add(state);
            updateLimits();
        });
        player.addRealTimeTaskNext(() -> state.receivedTick = tick);
    }

    @Override
    public void onPacketReceive(@NotNull PacketReceiveEvent event) {
        if (isTransaction(event.getPacketType())) {
            // The tick after the client got a state still waited for the old one. A client that is behind runs up to 10
            // of those at once, but it doesn't answer a transaction in between
            dropBefore(tick - 1);
            dropStepsBefore(tick - 1);
        } else if (isTickPacket(event.getPacketType())) {
            tick++;
            if (!possibleSteps.isEmpty()) updateLimits();
        }
    }

    public long getMinNanosPerTick() {
        return minNanosPerTick;
    }

    public long getMaxNanosPerTick() {
        return maxNanosPerTick;
    }

    private void dropBefore(int wantedTick) {
        int current = 0;
        for (int i = 1; i < possibleTickingStates.size() && possibleTickingStates.get(i).receivedTick <= wantedTick; i++) {
            current = i;
        }

        if (current > 0) {
            possibleTickingStates.subList(0, current).clear();
            updateLimits();
        }
    }

    // A newer step replaces the client's count, and the last one is over once its ticks have run
    private void dropStepsBefore(int wantedTick) {
        if (possibleSteps.isEmpty()) return;

        int current = 0;
        for (int i = 1; i < possibleSteps.size() && possibleSteps.get(i).receivedTick <= wantedTick; i++) {
            current = i;
        }

        possibleSteps.subList(0, current).clear();
        if (possibleSteps.size() == 1 && !possibleSteps.get(0).couldRun(tick)) {
            possibleSteps.clear();
        }
        updateLimits();
    }

    private boolean couldStep() {
        for (ClientStep step : possibleSteps) {
            if (step.couldRun(tick)) return true;
        }
        return false;
    }

    // The client takes a state's rate on its next frame and its frozen flag one tick later (TickRateManager#tick), so
    // until that tick it waits for the new rate under the old flag: every rate goes with its own flag and with the
    // flag of every state before it. A frozen client ticks at the normal rate, see Minecraft#getTickTargetMillis,
    // except for the ticks of a /tick step, which it runs at its rate
    private void updateLimits() {
        minNanosPerTick = Long.MAX_VALUE;
        maxNanosPerTick = Long.MIN_VALUE;
        boolean frozen = false, running = couldStep();
        for (ClientTickingState state : possibleTickingStates) {
            frozen |= state.frozen;
            running |= !state.frozen;
            if (frozen) {
                minNanosPerTick = Math.min(minNanosPerTick, DEFAULT_NANOS_PER_TICK);
                maxNanosPerTick = Math.max(maxNanosPerTick, DEFAULT_NANOS_PER_TICK);
            }
            if (running) {
                minNanosPerTick = Math.min(minNanosPerTick, state.nanosPerTick);
                maxNanosPerTick = Math.max(maxNanosPerTick, state.nanosPerTick);
            }
        }
    }

    private static final class ClientStep {
        private final int steps;
        // The tick the client surely had it by, MAX_VALUE until it answers the transaction after it
        private int receivedTick = Integer.MAX_VALUE;

        private ClientStep(int steps) {
            this.steps = steps;
        }

        // TickRateManager#tick counts one down a tick, and the tick after the last still waited for the rate
        private boolean couldRun(int tick) {
            return steps > 0 && (receivedTick == Integer.MAX_VALUE || tick <= receivedTick + steps + 1);
        }
    }

    private static final class ClientTickingState {
        // What its rate asks for while the client isn't frozen
        private final long nanosPerTick;
        private final boolean frozen;
        // The tick the client surely had it by, MAX_VALUE until it answers the transaction after it
        private int receivedTick = Integer.MAX_VALUE;

        private ClientTickingState(long nanosPerTick, boolean frozen) {
            this.nanosPerTick = nanosPerTick;
            this.frozen = frozen;
        }
    }
}

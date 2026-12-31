package ac.grim.grimac.utils.latency;

import ac.grim.grimac.checks.GrimProcessor;
import ac.grim.grimac.checks.type.PrePredictionPacketReceiveListener;
import ac.grim.grimac.checks.type.PreViaPacketSendListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.connection.ConnectionUtils;
import ac.grim.grimac.utils.math.GrimMath;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTickingState;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerTickingStep;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Range;

import java.util.ArrayList;

// see https://github.com/GrimAnticheat/Grim/issues/2609
public class CompensatedTickingState extends GrimProcessor implements PreViaPacketSendListener, PrePredictionPacketReceiveListener {
    private static final int DEFAULT_NANOS_PER_TICK = 50_000_000; // at tick rate 20
    private static final int MAX_NANOS_PER_TICK = 1_000_000_000; // at tick rate 1
    private static final double NANOS_PER_SECOND = 1_000_000_000L;
    private static final ClientTickingState DEFAULT_TICKING_STATE = new ClientTickingState(DEFAULT_NANOS_PER_TICK, false, Integer.MIN_VALUE);

    private final ArrayList<ClientTickingState> possibleTickingStates = new ArrayList<>(13);

    // use MIN_VALUE to give more time before overflow
    // +20 on this.tick is arbitrary, it's set to more than 12 to prevent underflow (and some more, just to be safe)
    private int tick = Integer.MIN_VALUE + 20;
    private int lastTransactionTick = this.tick; // the value of this.tick when they last answered a transaction
    private int previousTransactionTick = this.tick; // the value of lastTransactionTick at their previous tick
    private int confirmedTick = Integer.MIN_VALUE; // they must be using everything they received up to this tick
    private @Range(from = DEFAULT_NANOS_PER_TICK, to = MAX_NANOS_PER_TICK) int minNanosPerTick = DEFAULT_NANOS_PER_TICK;
    private @Range(from = DEFAULT_NANOS_PER_TICK, to = MAX_NANOS_PER_TICK) int maxNanosPerTick = DEFAULT_NANOS_PER_TICK;

    private boolean couldBeFrozen;
    private boolean mustBeFrozen;

    // a frozen client runs the ticks of a /tick step at its tick rate
    private int stepTick = Integer.MIN_VALUE; // the value of this.tick when they received it
    private int lastStepTick = Integer.MIN_VALUE; // the value of this.tick at the last tick of it

    public CompensatedTickingState(@NotNull GrimPlayer player) {
        super(player);
        // use a constant to save memory for players that never get a custom ticking state
        possibleTickingStates.add(DEFAULT_TICKING_STATE);
    }

    @Override
    public void onPreViaPacketSend(@NotNull PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.TICKING_STEP) {
            int steps = new WrapperPlayServerTickingStep(event).getTickSteps();

            sendBundledTransaction(event);

            player.addRealTimeTaskNow(() -> {
                stepTick = this.tick;
                lastStepTick = this.tick + steps;
            });
            return;
        }

        if (event.getPacketType() != PacketType.Play.Server.TICKING_STATE) return;

        WrapperPlayServerTickingState packet = new WrapperPlayServerTickingState(event);

        float tickRate = GrimMath.clamp(packet.getTickRate(), 1f, 20f);
        int nanosPerTick = (int) (NANOS_PER_SECOND / tickRate);
        boolean frozen = packet.isFrozen();

        sendBundledTransaction(event);

        player.addRealTimeTaskNow(() -> {
            // there can be more than one for the same tick, the client waited a part of it with each of them
            possibleTickingStates.add(new ClientTickingState(nanosPerTick, frozen, this.tick));

            minNanosPerTick = Math.min(minNanosPerTick, nanosPerTick);
            maxNanosPerTick = Math.max(maxNanosPerTick, nanosPerTick);
            updateFrozenCache();
        });
    }

    private void sendBundledTransaction(@NotNull PacketSendEvent event) {
        // These packets were added after bundle packets, so this is always safe.
        if (!player.packetStateData.sendingBundlePacket) {
            ConnectionUtils.sendPacketPreVia(player, new WrapperPlayServerBundle());
            event.getTasksAfterSend().add(() -> ConnectionUtils.sendPacketPreVia(player, new WrapperPlayServerBundle()));
        }

        player.sendTransaction();
    }

    @Override
    public void onPrePredictionPacketReceive(@NotNull PacketReceiveEvent event) {
        if (isTransaction(event.getPacketType())) {
            // If the client answers a transaction, they must be using the newest ticking state...
            // unless they received the newest ticking state in the same frame as this transaction,
            // in which case, they are using the previous one.
            lastTransactionTick = this.tick;
        } else if (isTickPacket(event.getPacketType())) {
            // the timer checks are called after this, so this is the tick they count
            this.tick++;
            // if the client receives a tick rate change during a lag spike,
            // the client can use the old value for up to 10 ticks. Thanks Mojang.
            // They also cannot answer any transactions during these 10 ticks.
            //
            // The first tick after that frame can still be somewhere in between. The client only
            // remembers how much of a tick has passed, so if the tick rate goes from 20 to 2
            // after 40 of 50 ms, it waits another 20% of 500 ms. The tick after that one is safe,
            // which is the 12th one they send, or the second one after a transaction.
            confirmedTick = Math.max(previousTransactionTick - 1, this.tick - 12);
            previousTransactionTick = lastTransactionTick;

            if (possibleTickingStates.size() > 1) {
                dropBefore(confirmedTick);
                updateFrozenCache();
            }
        }
    }

    // The client's frozen state is updated on the tick after it receives the update. (Thanks Mojang!)
    // Additionally, the client may use the old value for up to 10 ticks
    // if they received the new ticking state in a lag spike.
    private void updateFrozenCache() {
        mustBeFrozen = true;
        couldBeFrozen = false;

        for (ClientTickingState tickingState : possibleTickingStates) {
            // The next tick only applies it, so the one after that is the first one that can be shorter.
            // Unfreezing counts right away, without tick ends a still client only sends something every 20 ticks.
            if (tickingState.frozen() && tickingState.tick() >= this.tick - 1) continue;
            if (tickingState.frozen()) {
                couldBeFrozen = true;
            } else {
                mustBeFrozen = false;
            }
        }
    }

    public boolean couldBeFrozen() {
        return couldBeFrozen;
    }

    public boolean mustBeFrozen() {
        return mustBeFrozen;
    }

    private boolean couldBeStepping() {
        return lastStepTick > confirmedTick;
    }

    private boolean mustBeStepping() {
        // The tick after the last step freezes them again, they still wait for that one at the tick rate.
        // Without tick ends we don't see every tick, they could be done with the step long before that.
        return stepTick <= confirmedTick && this.tick <= lastStepTick + 1 && player.supportsEndTick();
    }

    public @Range(from = DEFAULT_NANOS_PER_TICK, to = MAX_NANOS_PER_TICK) int getMinNanosPerTick() {
        if (couldBeFrozen() && !mustBeStepping()) {
            return DEFAULT_NANOS_PER_TICK;
        }

        return minNanosPerTick;
    }

    public @Range(from = DEFAULT_NANOS_PER_TICK, to = MAX_NANOS_PER_TICK) int getMaxNanosPerTick() {
        if (mustBeFrozen() && !couldBeStepping()) {
            return DEFAULT_NANOS_PER_TICK;
        }

        return maxNanosPerTick;
    }

    private void dropBefore(int wantedTick) {
        // ensure the latest ticking state is kept if wantedTick
        // is higher than any ticking state tick in the list
        while (possibleTickingStates.size() > 1 && possibleTickingStates.get(1).tick() <= wantedTick) {
            possibleTickingStates.remove(0);
        }

        minNanosPerTick = Integer.MAX_VALUE;
        maxNanosPerTick = Integer.MIN_VALUE;
        for (ClientTickingState tickingState : possibleTickingStates) {
            minNanosPerTick = Math.min(minNanosPerTick, tickingState.nanosPerTick());
            maxNanosPerTick = Math.max(maxNanosPerTick, tickingState.nanosPerTick());
        }
    }

    private record ClientTickingState(@Range(from = DEFAULT_NANOS_PER_TICK, to = MAX_NANOS_PER_TICK) int nanosPerTick, boolean frozen, int tick) {}
}

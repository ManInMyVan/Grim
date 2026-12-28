package ac.grim.grimac.checks.impl;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.checks.GrimProcessor;
import ac.grim.grimac.checks.type.PreViaPacketReceiveListener;
import ac.grim.grimac.checks.type.PreViaPacketSendListener;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.event.ProtocolPacketEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.packettype.ServerBoundPacket;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.client.*;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import lombok.SneakyThrows;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;

public class PacketLogger extends GrimProcessor implements PreViaPacketReceiveListener, PreViaPacketSendListener {
    private static final IdentityHashMap<PacketTypeCommon, PacketWriter<PacketReceiveEvent>> vals_c = new IdentityHashMap<>();
    private static final IdentityHashMap<PacketTypeCommon, PacketWriter<PacketSendEvent>> vals_s = new IdentityHashMap<>();
    private static final HashSet<PacketTypeCommon> excludedPackets = new HashSet<>();
    private static final boolean LOG_SENT = false;
    private static final boolean LOG_RECEIVED = true;
    private static final boolean IGNORE_CLUTTER = true;
    private static final File dir = new File(GrimAPI.INSTANCE.getGrimPlugin().getDataFolder().getPath() + "\\packetlog");
    private long last = -1;
    private final File file = new File(GrimAPI.INSTANCE.getGrimPlugin().getDataFolder().getPath() + "\\packetlog\\" + player.getName() + ".txt");

    public PacketLogger(GrimPlayer player) {
        super(player);
    }

    @Override
    public void onPreViaPacketReceive(@NotNull PacketReceiveEvent event) {
        if (event.getConnectionState() != ConnectionState.PLAY) return;
        if (LOG_RECEIVED && !excludedPackets.contains(event.getPacketType())) {
            log(event, vals_c.computeIfAbsent(event.getPacketType(), PacketLogger::fields), new StringBuilder("(Receive) "));
        }
    }

    @Override
    public void onPreViaPacketSend(@NotNull PacketSendEvent event) {
        if (event.getConnectionState() != ConnectionState.PLAY) return;
        if (LOG_SENT && !excludedPackets.contains(event.getPacketType())) {
            log(event, vals_s.computeIfAbsent(event.getPacketType(), PacketLogger::fields), new StringBuilder("(Send) "));
        }
    }

    private <E extends ProtocolPacketEvent> void log(E event, PacketWriter<E> writer, StringBuilder message) {
        message.append(event.getPacketType());

        if (writer != null) {
            HashMap<String, Object> fields = new HashMap<>();
            writer.write(event, fields);
            message.append(fields);
        }

        log(message);
    }

    @SneakyThrows
    private void log(Object o) {
        dir.mkdir();
        file.createNewFile();
        Writer output = new BufferedWriter(new FileWriter(file, true));
        long now = System.currentTimeMillis();
        long delay = last == -1 ? 0 : now - last;
        last = now;
        output.append(delay + "ms " + o + "\n");
        output.close();
    }

    public interface PacketWriter<E extends ProtocolPacketEvent> {
        void write(E event, Map<String, Object> fields);
    }

    @Contract(pure = true)
    private static <E extends ProtocolPacketEvent> @Nullable PacketWriter<E> fields(PacketTypeCommon type) {
        return fields(type, (a, b) -> false);
    }

    @SneakyThrows
    @Contract(pure = true)
    private static <P extends PacketWrapper<?>, E extends ProtocolPacketEvent> @Nullable PacketWriter<E> fields(PacketTypeCommon type, BiPredicate<String, P> ignored) {
        if (type.getWrapperClass() == null || getWrapperFields(type.getWrapperClass()).length == 0) {
            return null;
        }

        @SuppressWarnings("unchecked")
        Constructor<P> ctor = (Constructor<P>) type.getWrapperClass().getConstructor(
                type instanceof ServerBoundPacket ? PacketReceiveEvent.class : PacketSendEvent.class
        );

        return fields(event -> {
            try {
                return ctor.newInstance(event);
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        }, ignored);
    }

    @Contract(value = "_ -> new", pure = true)
    private static <P extends PacketWrapper<?>, E extends ProtocolPacketEvent> @NotNull PacketWriter<E> fields(Function<E, P> get) {
        return fields(get, (a, b) -> false);
    }

    @Contract(value = "_, _ -> new", pure = true)
    private static <P extends PacketWrapper<?>, E extends ProtocolPacketEvent> @NotNull PacketWriter<E> fields(Function<E, P> get, BiPredicate<String, P> ignored) {
        return new PacketWriter<>() {
            private Field[] fields;

            @SneakyThrows
            @Override
            public void write(E event, Map<String, Object> map) {
                P packet = get.apply(event);

                if (fields == null) {
                    fields = getWrapperFields(packet.getClass());
                }

                for (Field field : fields) {
                    if (!ignored.test(field.getName(), packet)) {
                        map.put(field.getName(), field.get(packet));
                    }
                }
            }
        };
    }

    private static Field[] getWrapperFields(Class<?> cls) {
        if (cls == null || cls == PacketWrapper.class) {
            return new Field[0];
        }

        Field[] superFields = getWrapperFields(cls.getSuperclass());
        Field[] filteredThisFields = Arrays.stream(cls.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !field.isSynthetic())
                .toArray(Field[]::new);

        Field[] allFields = new Field[superFields.length + filteredThisFields.length];
        System.arraycopy(superFields, 0, allFields, 0, superFields.length);
        System.arraycopy(filteredThisFields, 0, allFields, superFields.length, filteredThisFields.length);

        for (Field field : allFields) {
            field.setAccessible(true);
        }
        return allFields;
    }

    static {
        if (IGNORE_CLUTTER) {
            // chat
            excludedPackets.add(PacketType.Play.Client.TAB_COMPLETE);
            excludedPackets.add(PacketType.Play.Client.CHAT_SESSION_UPDATE);
            excludedPackets.add(PacketType.Play.Client.CHAT_ACK);
            excludedPackets.add(PacketType.Play.Client.CHAT_COMMAND);
            excludedPackets.add(PacketType.Play.Client.CHAT_COMMAND_UNSIGNED);
            excludedPackets.add(PacketType.Play.Client.CHAT_PREVIEW);
            excludedPackets.add(PacketType.Play.Server.CHAT_MESSAGE);
            excludedPackets.add(PacketType.Play.Server.CHAT_PREVIEW_PACKET);
            excludedPackets.add(PacketType.Play.Server.DELETE_CHAT);
            excludedPackets.add(PacketType.Play.Server.DISGUISED_CHAT);
            excludedPackets.add(PacketType.Play.Server.SYSTEM_CHAT_MESSAGE);
            excludedPackets.add(PacketType.Play.Server.CUSTOM_CHAT_COMPLETIONS);
            excludedPackets.add(PacketType.Play.Server.DISPLAY_CHAT_PREVIEW);
            excludedPackets.add(PacketType.Play.Server.PLAYER_CHAT_HEADER);
            excludedPackets.add(PacketType.Play.Server.TAB_COMPLETE);
            excludedPackets.add(PacketType.Play.Server.DECLARE_COMMANDS);

            // title, scoreboard, etc
            excludedPackets.add(PacketType.Play.Server.TITLE);
            excludedPackets.add(PacketType.Play.Server.SET_TITLE_SUBTITLE);
            excludedPackets.add(PacketType.Play.Server.SET_TITLE_TEXT);
            excludedPackets.add(PacketType.Play.Server.SET_TITLE_TIMES);
            excludedPackets.add(PacketType.Play.Server.CLEAR_TITLES);
            excludedPackets.add(PacketType.Play.Server.UPDATE_SCORE);
            excludedPackets.add(PacketType.Play.Server.SCOREBOARD_OBJECTIVE);
            excludedPackets.add(PacketType.Play.Server.RESET_SCORE);
            excludedPackets.add(PacketType.Play.Server.DISPLAY_SCOREBOARD);
            excludedPackets.add(PacketType.Play.Server.BOSS_BAR);
            excludedPackets.add(PacketType.Play.Server.ACTION_BAR);
            excludedPackets.add(PacketType.Play.Server.PLAYER_LIST_HEADER_AND_FOOTER);

            // sounds
            excludedPackets.add(PacketType.Play.Server.STOP_SOUND);
            excludedPackets.add(PacketType.Play.Server.SOUND_EFFECT);
            excludedPackets.add(PacketType.Play.Server.ENTITY_SOUND_EFFECT);
            excludedPackets.add(PacketType.Play.Server.NAMED_SOUND_EFFECT);

            // other stuff
            excludedPackets.add(PacketType.Play.Server.SET_EXPERIENCE);
            excludedPackets.add(PacketType.Play.Server.SET_COMPRESSION);
            excludedPackets.add(PacketType.Play.Server.TIME_UPDATE);
            excludedPackets.add(PacketType.Play.Server.WAYPOINT);
            excludedPackets.add(PacketType.Play.Server.SELECT_ADVANCEMENTS_TAB);
            excludedPackets.add(PacketType.Play.Server.LOW_DISK_SPACE_WARNING);
            excludedPackets.add(PacketType.Play.Server.RESOURCE_PACK_SEND);
            excludedPackets.add(PacketType.Play.Server.RESOURCE_PACK_REMOVE);
            excludedPackets.add(PacketType.Play.Server.UPDATE_ADVANCEMENTS);
            excludedPackets.add(PacketType.Play.Server.SCULK_VIBRATION_SIGNAL);
            excludedPackets.add(PacketType.Play.Server.SERVER_DIFFICULTY);
            excludedPackets.add(PacketType.Play.Server.SERVER_LINKS);
            excludedPackets.add(PacketType.Play.Server.SERVER_DATA);
            excludedPackets.add(PacketType.Play.Server.UPDATE_ENTITY_NBT);
            excludedPackets.add(PacketType.Play.Client.DEBUG_PING);
        }

        vals_c.put(PacketType.Play.Client.INTERACT_ENTITY, (event, fields) -> {
            WrapperPlayClientInteractEntity wrapper = new WrapperPlayClientInteractEntity(event);
            fields.put("action", wrapper.getAction());
            fields.put("entityID", wrapper.getEntityId());
            Vector3d location = wrapper.getLocation();
            if (location != null) fields.put("location", location);
            if (wrapper.getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                fields.put("hand", wrapper.getHand());
            }
            wrapper.isSneaking().ifPresent(sneaking -> fields.put("sneaking", sneaking));
        });

        PacketWriter<PacketReceiveEvent> clientWriter;
        vals_c.put(PacketType.Play.Client.PLAYER_POSITION, clientWriter = (event, fields) -> {
            WrapperPlayClientPlayerFlying wrapper = new WrapperPlayClientPlayerFlying(event);
            fields.put("flags", wrapper.getFlags());
            fields.put("onGround", wrapper.isOnGround());

            if (event.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_21_2)) {
                fields.put("horizontalCollision", wrapper.isHorizontalCollision());
            }

            if (wrapper.hasPositionChanged()) {
                fields.put("x", wrapper.getLocation().getX());
                fields.put("y", wrapper.getLocation().getY());
                fields.put("z", wrapper.getLocation().getZ());
            }

            if (wrapper.hasRotationChanged()) {
                fields.put("yaw", wrapper.getLocation().getYaw());
                fields.put("pitch", wrapper.getLocation().getPitch());
            }
        });
        vals_c.put(PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION, clientWriter);
        vals_c.put(PacketType.Play.Client.PLAYER_ROTATION, clientWriter);
        vals_c.put(PacketType.Play.Client.PLAYER_FLYING, clientWriter);

        vals_c.put(PacketType.Play.Client.USE_ITEM, (event, fields) -> {
            WrapperPlayClientUseItem wrapper = new WrapperPlayClientUseItem(event);
            fields.put("hand", wrapper.getHand());
            if (event.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_19)) {
                fields.put("sequence", wrapper.getSequence());
                if (event.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_21)) {
                    fields.put("yaw", wrapper.getYaw());
                    fields.put("pitch", wrapper.getPitch());
                }
            }
        });

        vals_s.put(PacketType.Play.Server.PLAYER_POSITION_AND_LOOK, (event, fields) -> {
            WrapperPlayServerPlayerPositionAndLook wrapper = new WrapperPlayServerPlayerPositionAndLook(event);
            if (wrapper.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_9)) {
                fields.put("teleportId", wrapper.getTeleportId());
            }

            fields.put("position", MessageUtil.toUnlabledString(wrapper.getPosition()));
            fields.put("yaw", wrapper.getYaw());
            fields.put("pitch", wrapper.getPitch());

            if (wrapper.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_21_2)) {
                fields.put("velocity", MessageUtil.toUnlabledString(wrapper.getDeltaMovement()));
            }

            fields.put("flags", wrapper.getRelativeFlags().getFullMask());
            if (wrapper.getServerVersion().isNewerThanOrEquals(ServerVersion.V_1_17)
                    && wrapper.getServerVersion().isOlderThanOrEquals(ServerVersion.V_1_19_3)) {
                fields.put("dismountVehicle", wrapper.isDismountVehicle());
            }
        });
    }
}

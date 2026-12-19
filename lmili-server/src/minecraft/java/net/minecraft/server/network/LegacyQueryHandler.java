package net.minecraft.server.network;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.net.SocketAddress;
import java.util.Locale;
import net.minecraft.server.ServerInfo;
import org.slf4j.Logger;

public class LegacyQueryHandler extends ChannelInboundHandlerAdapter {
    private static final Logger LOGGER = LogUtils.getLogger();
    private final ServerInfo server;

    public LegacyQueryHandler(final ServerInfo server) {
        this.server = server;
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        ByteBuf in = (ByteBuf)msg;
        in.markReaderIndex();
        boolean connectNormally = true;

        try {
            try {
                if (in.readUnsignedByte() != 254) {
                    return;
                }

                SocketAddress socket = ctx.channel().remoteAddress();
                int length = in.readableBytes();
                if (length == 0) {
                    LOGGER.debug("Ping: (<1.3.x) from {}", net.minecraft.server.MinecraftServer.getServer().logIPs() ? socket : "<ip address withheld>"); // Paper - Respect logIPs option
                    // Paper start - Call PaperServerListPingEvent
                    final String body = createVersion0Response(socket);
                    if (body == null) {
                        ctx.close();
                    } else {
                        sendFlushAndClose(ctx, createLegacyDisconnectPacket(ctx.alloc(), body));
                    }
                    // Paper end - Call PaperServerListPingEvent
                } else {
                    if (in.readUnsignedByte() != 1) {
                        return;
                    }

                    if (in.isReadable()) {
                        // Paper start - Make legacy ping handler more reliable
                        // Only check the packet ID, the rest might not have arrived yet.
                        // Only checking the ID means losing the virtual host and real protocol version in the event, "downgrading" to 1.4-1.5 behavior
                        if (in.readUnsignedByte() != LegacyProtocolUtils.CUSTOM_PAYLOAD_PACKET_ID) {
                            // Paper end - Make legacy ping handler more reliable
                            return;
                        }

                        LOGGER.debug("Ping: (1.6) from {}", net.minecraft.server.MinecraftServer.getServer().logIPs() ? socket : "<ip address withheld>"); // Paper - Respect logIPs option
                    } else {
                        LOGGER.debug("Ping: (1.4-1.5.x) from {}", net.minecraft.server.MinecraftServer.getServer().logIPs() ? socket : "<ip address withheld>"); // Paper - Respect logIPs option
                    }

                    // Paper start - Call PaperServerListPingEvent
                    String body = createVersion1Response(this.server, socket);
                    if (body == null) {
                        ctx.close();
                    } else {
                        sendFlushAndClose(ctx, createLegacyDisconnectPacket(ctx.alloc(), body));
                    }
                    // Paper end - Call PaperServerListPingEvent
                }

                in.release();
                connectNormally = false;
            } catch (RuntimeException var11) {
            }
        } finally {
            if (connectNormally) {
                in.resetReaderIndex();
                ctx.channel().pipeline().remove(this);
                ctx.fireChannelRead(msg);
            }
        }
    }

    private static boolean readCustomPayloadPacket(final ByteBuf in) {
        short packetId = in.readUnsignedByte();
        if (packetId != 250) {
            return false;
        }

        String channelId = LegacyProtocolUtils.readLegacyString(in);
        if (!"MC|PingHost".equals(channelId)) {
            return false;
        }

        int payloadSize = in.readUnsignedShort();
        if (in.readableBytes() != payloadSize) {
            return false;
        }

        short protocolVersion = in.readUnsignedByte();
        if (protocolVersion < 73) {
            return false;
        }

        String host = LegacyProtocolUtils.readLegacyString(in);
        int port = in.readInt();
        return port <= 65535;
    }

    // Paper start - Call PaperServerListPingEvent and use results
    private static @org.jspecify.annotations.Nullable String createVersion0Response(final SocketAddress socket) {
        com.destroystokyo.paper.event.server.PaperServerListPingEvent event = com.destroystokyo.paper.network.PaperLegacyStatusClient.processRequest(net.minecraft.server.MinecraftServer.getServer(), socket, 39, null);
        if (event == null) {
            return null;
        }
        return String.format(Locale.ROOT, "%s§%d§%d", com.destroystokyo.paper.network.PaperLegacyStatusClient.getUnformattedMotd(event), event.getNumPlayers(), event.getMaxPlayers());
    }

    private static @org.jspecify.annotations.Nullable String createVersion1Response(final ServerInfo server, final SocketAddress socket) {
        com.destroystokyo.paper.event.server.PaperServerListPingEvent event = com.destroystokyo.paper.network.PaperLegacyStatusClient.processRequest(net.minecraft.server.MinecraftServer.getServer(), socket, LegacyProtocolUtils.FAKE_PROTOCOL_VERSION, null);
        if (event == null) {
            return null;
        }
        return String.format(
            Locale.ROOT,
            "§1\u0000%d\u0000%s\u0000%s\u0000%d\u0000%d",
            event.getProtocolVersion(),
            event.getVersion(),
            com.destroystokyo.paper.network.PaperLegacyStatusClient.getMotd(event),
            event.getNumPlayers(),
            event.getMaxPlayers()
        );
        // Paper end - Call PaperServerListPingEvent
    }

    private static void sendFlushAndClose(final ChannelHandlerContext ctx, final ByteBuf out) {
        ctx.pipeline().firstContext().writeAndFlush(out).addListener(ChannelFutureListener.CLOSE);
    }

    private static ByteBuf createLegacyDisconnectPacket(final ByteBufAllocator alloc, final String reason) {
        ByteBuf out = alloc.buffer();
        out.writeByte(255);
        LegacyProtocolUtils.writeLegacyString(out, reason);
        return out;
    }
}

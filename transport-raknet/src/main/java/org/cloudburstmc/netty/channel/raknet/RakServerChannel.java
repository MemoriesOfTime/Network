/*
 * Copyright 2022 CloudburstMC
 *
 * CloudburstMC licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.cloudburstmc.netty.channel.raknet;

import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.ServerChannel;
import io.netty.channel.socket.DatagramChannel;
import io.netty.util.concurrent.PromiseCombiner;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import net.jodah.expiringmap.ExpirationPolicy;
import net.jodah.expiringmap.ExpiringMap;
import org.cloudburstmc.netty.channel.proxy.ProxyChannel;
import org.cloudburstmc.netty.channel.raknet.config.DefaultRakServerConfig;
import org.cloudburstmc.netty.channel.raknet.config.RakChannelOption;
import org.cloudburstmc.netty.channel.raknet.config.RakServerChannelConfig;
import org.cloudburstmc.netty.channel.raknet.config.RakServerCookieMode;
import org.cloudburstmc.netty.channel.raknet.config.RakServerMetrics;
import org.cloudburstmc.netty.handler.codec.raknet.common.UnconnectedPongEncoder;
import org.cloudburstmc.netty.handler.codec.raknet.server.RakProxyServerHandler;
import org.cloudburstmc.netty.handler.codec.raknet.server.RakServerOfflineHandler;
import org.cloudburstmc.netty.handler.codec.raknet.server.RakServerRateLimiter;
import org.cloudburstmc.netty.handler.codec.raknet.server.RakServerRouteHandler;
import org.cloudburstmc.netty.handler.codec.raknet.server.RakServerTailHandler;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class RakServerChannel extends ProxyChannel<DatagramChannel> implements ServerChannel {

    private static final InternalLogger log = InternalLoggerFactory.getInstance(RakServerChannel.class);

    private final RakServerChannelConfig config;
    private final Map<SocketAddress, RakChildChannel> childChannelMap = new ConcurrentHashMap<>();
    private final Consumer<RakChannel> childConsumer;

    private boolean pipelineInitialized;
    private ExpiringMap<InetSocketAddress, InetSocketAddress> clientAddresses = null;

    public RakServerChannel(DatagramChannel channel) {
        this(channel, null);
    }

    public RakServerChannel(DatagramChannel channel, Consumer<RakChannel> childConsumer) {
        super(channel);
        this.childConsumer = childConsumer;
        this.config = new DefaultRakServerConfig(this);

        channel.closeFuture().addListener(future -> {
            if (!future.isSuccess()) {
                log.warn("RakServerChannel closed unsuccessfully", future.cause());
            } else if (future.cause() != null) {
                log.warn("RakServerChannel closed with cause", future.cause());
            }
        });
    }

    @Override
    public ChannelPipeline pipeline() {
        if (!this.pipelineInitialized) {
            this.pipelineInitialized = true;
            initPipeline();
        }
        return super.pipeline();
    }

    protected void initPipeline() {
        this.clientAddresses = this.config().getProxyProtocol()
                ? ExpiringMap.builder()
                  .expiration(RakConstants.SESSION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                  .expirationPolicy(ExpirationPolicy.ACCESSED).build()
                : null;
        if (this.config().getProxyProtocol()) {
            this.pipeline().addLast(RakProxyServerHandler.NAME, new RakProxyServerHandler(this));
        }
        this.pipeline().addLast(UnconnectedPongEncoder.NAME, UnconnectedPongEncoder.INSTANCE);
        if (this.config().getPacketLimit() > 0) { // No point in enabling this.
            this.pipeline().addLast(RakServerRateLimiter.NAME, new RakServerRateLimiter(this));
        }
        this.pipeline().addLast(RakServerOfflineHandler.NAME, new RakServerOfflineHandler(this));
        this.pipeline().addLast(RakServerRouteHandler.NAME, new RakServerRouteHandler(this));
        this.pipeline().addLast(RakServerTailHandler.NAME, RakServerTailHandler.INSTANCE);
    }

    /**
     * Create new child channel assigned to remote address.
     *
     * @param address         remote address of new connection.
     * @param localAddress    local address the connection was received on.
     * @param clientGuid      unique GUID of the connecting client.
     * @param mtu             negotiated MTU for this connection.
     * @param protocolVersion RakNet protocol version from the handshake cookie, or 0 if not available.
     * @return the creation result. Its channel is {@code null} if a non-replaceable channel already exists,
     *         the server is full or the throttle turned the client away.
     */
    public ChildChannelCreationResult createChildChannel(InetSocketAddress address, InetSocketAddress localAddress, long clientGuid, int mtu, int protocolVersion) {
        RakServerMetrics metrics = this.config().getMetrics();
        RakChildChannel existingChannel = this.childChannelMap.get(address);
        RakServerCookieMode cookieMode = this.config().getCookieMode();
        boolean trustedIp = cookieMode != RakServerCookieMode.NONE
                && cookieMode != RakServerCookieMode.STATELESS
                && cookieMode != RakServerCookieMode.OFF;
        if (existingChannel != null
                && existingChannel.config().getGuid() == clientGuid
                && existingChannel.config().getMtu() == mtu
                && Objects.equals(existingChannel.localAddress(), localAddress)
                && !existingChannel.isActive()) {
            return ChildChannelCreationResult.existing(existingChannel);
        }
        if (trustedIp && existingChannel != null) {
            existingChannel.close();
        } else if (existingChannel != null) {
            // Could be spoofed, so we don't close the existing channel.
            if (metrics != null) {
                metrics.alreadyConnected(address);
            }
            return ChildChannelCreationResult.alreadyConnected();
        }

        int maxConnections = this.config().getMaxConnections();
        if (existingChannel == null && maxConnections > 0 && this.childChannelMap.size() >= maxConnections) {
            return ChildChannelCreationResult.noFreeIncomingConnections();
        }

        InetSocketAddress clientAddress = this.getClientAddress(address);
        if (this.config().getThrottle() != null && !this.config().getThrottle().accept(clientAddress)) {
            if (metrics != null) {
                metrics.connectionThrottled(clientAddress);
            }
            return ChildChannelCreationResult.throttled();
        }

        RakChildChannel channel = new RakChildChannel(address, localAddress, clientAddress, this, clientGuid, mtu, childConsumer);
        // Set before fireChannelRead because initChannel runs async on the child worker thread.
        if (protocolVersion != 0) {
            channel.config().setOption(RakChannelOption.RAK_PROTOCOL_VERSION, protocolVersion);
        }
        // Map before firing, as initChannel may close the channel inline and onChildClosed must unmap it.
        this.childChannelMap.put(address, channel);
        // Fire channel thought ServerBootstrap,
        // register to eventLoop, assign default options and attributes
        try {
            if (metrics != null) {
                metrics.channelOpen(clientAddress);
            }
            this.pipeline().fireChannelRead(channel).fireChannelReadComplete();
        } catch (Throwable t) {
            this.childChannelMap.remove(address, channel);
            try {
                channel.close();
            } catch (Throwable closeCause) {
                log.warn("Failed to close rejected child channel {}", channel, closeCause);
            }
            throw t;
        }
        return ChildChannelCreationResult.success(channel);
    }

    public boolean hasCapacityFor(InetSocketAddress address) {
        if (this.childChannelMap.containsKey(address)) {
            return true;
        }
        int maxConnections = this.config().getMaxConnections();
        return maxConnections <= 0 || this.childChannelMap.size() < maxConnections;
    }

    public RakChildChannel getChildChannel(SocketAddress address) {
        return this.childChannelMap.get(address);
    }

    void onChildClosed(RakChildChannel channel) {
        // A replacement for the same address may already be mapped
        this.childChannelMap.remove(channel.remoteOrProxyAddress(), channel);

        if (this.config().getMetrics() != null) {
            this.config().getMetrics().channelClose(channel.remoteAddress());
        }

        Runnable destroyTask = channel::destroyRakPipeline;
        EventLoop eventLoop = channel.eventLoopOrNull();
        if (eventLoop == null || eventLoop.inEventLoop()) {
            destroyTask.run();
        } else {
            eventLoop.execute(destroyTask);
        }

        if (this.config().getThrottle() != null) {
            this.config().getThrottle().closed(channel.remoteAddress());
        }
    }

    @Override
    public void onCloseTriggered(ChannelPromise promise) {
        if (log.isTraceEnabled()) {
            log.trace("Closing RakServerChannel: {}", Thread.currentThread().getName(), new Throwable());
        }
        promise.addListener(future -> {
            if (!future.isSuccess()) {
                log.warn("Failed to close RakServerChannel", future.cause());
            }
        });

        PromiseCombiner combiner = new PromiseCombiner(this.eventLoop());
        this.childChannelMap.values().forEach(channel -> combiner.add(channel.close()));

        ChannelPromise combinedPromise = this.newPromise();
        combinedPromise.addListener(future -> super.onCloseTriggered(promise));
        combiner.finish(combinedPromise);
    }

    public boolean tryBlockAddress(InetSocketAddress address, long time, TimeUnit unit) {
        RakServerRateLimiter rateLimiter = this.pipeline().get(RakServerRateLimiter.class);
        if (rateLimiter != null) {
            return rateLimiter.blockAddress(address, time, unit);
        }
        return false;
    }

    @Override
    public RakServerChannelConfig config() {
        return this.config;
    }

    public InetSocketAddress getClientAddress(InetSocketAddress address) {
        return this.clientAddresses != null ? this.clientAddresses.get(address) : address;
    }

    public void setClientAddress(InetSocketAddress address, InetSocketAddress clientAddress) {
        this.clientAddresses.put(address, clientAddress);
    }

    public static final class ChildChannelCreationResult {
        private final RakChildChannel channel;
        private final ChildChannelCreationFailure failure;

        private ChildChannelCreationResult(RakChildChannel channel, ChildChannelCreationFailure failure) {
            this.channel = channel;
            this.failure = failure;
        }

        public static ChildChannelCreationResult success(RakChildChannel channel) {
            return new ChildChannelCreationResult(channel, ChildChannelCreationFailure.NONE);
        }

        public static ChildChannelCreationResult existing(RakChildChannel channel) {
            return new ChildChannelCreationResult(channel, ChildChannelCreationFailure.EXISTING_CHANNEL);
        }

        public static ChildChannelCreationResult alreadyConnected() {
            return new ChildChannelCreationResult(null, ChildChannelCreationFailure.ALREADY_CONNECTED);
        }

        public static ChildChannelCreationResult noFreeIncomingConnections() {
            return new ChildChannelCreationResult(null, ChildChannelCreationFailure.NO_FREE_INCOMING_CONNECTIONS);
        }

        public static ChildChannelCreationResult throttled() {
            return new ChildChannelCreationResult(null, ChildChannelCreationFailure.THROTTLED);
        }

        public RakChildChannel channel() {
            return this.channel;
        }

        public ChildChannelCreationFailure failure() {
            return this.failure;
        }
    }

    public enum ChildChannelCreationFailure {
        NONE,
        EXISTING_CHANNEL,
        ALREADY_CONNECTED,
        NO_FREE_INCOMING_CONNECTIONS,
        THROTTLED
    }
}

package com.test.redis.demo.queue;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

public final class RedisTestSupport {
    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:6.2.20-alpine");

    private RedisTestSupport() {
    }

    public static GenericContainer<?> newRedisContainer() {
        GenericContainer<?> container = new GenericContainer<>(REDIS_IMAGE);
        container.addExposedPort(6379);
        return container;
    }
}

package com.rex.hotel.service;

import com.rex.hotel.config.RedisConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class TokenBlacklistService {

    private final RedisTemplate<String, Object> mRedisTemplate;

    private final String BLACKLIST_PREFIX = "blacklist";

    public void blacklist(String jit, long expiryInSeconds) {
        mRedisTemplate.opsForValue().set(BLACKLIST_PREFIX + jit ,"revoked", expiryInSeconds, TimeUnit.SECONDS);
    }

    public boolean isBlacklisted(String jit) {
        return Boolean.TRUE.equals(mRedisTemplate.hasKey(BLACKLIST_PREFIX + jit));
    }
}

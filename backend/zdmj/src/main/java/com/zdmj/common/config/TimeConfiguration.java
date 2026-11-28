package com.zdmj.common.config;

import java.time.Clock;
import java.time.ZoneId;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 应用时钟。测试可以提供 {@code @Primary} 的可变时钟替换本 Bean。
 */
@Configuration
public class TimeConfiguration {

    /** 业务日期和数据库本地时间统一采用上海时区。 */
    public static final ZoneId ZONE_ID = ZoneId.of("Asia/Shanghai");

    @Bean
    public Clock applicationClock() {
        return Clock.system(ZONE_ID);
    }
}

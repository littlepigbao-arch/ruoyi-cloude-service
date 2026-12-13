package com.ruoyi.inventory.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import com.ruoyi.inventory.client.HttpInventory909Client;
import com.ruoyi.inventory.client.Inventory909Client;

/**
 * C909 单机清册 909 链路装配。
 *
 * bean 构造不校验上游地址：配置缺失只让 909 接口返回 NOT_CONFIGURED，
 * 不影响 C919 的 InventoryClient / InventoryProperties 装配（P2-12）。
 *
 * @author ruoyi
 */
@Configuration
@EnableConfigurationProperties(Inventory909Properties.class)
public class Inventory909ServiceConfig
{
    @Bean
    public Inventory909Client inventory909Client(Inventory909Properties properties)
    {
        return new HttpInventory909Client(properties);
    }
}

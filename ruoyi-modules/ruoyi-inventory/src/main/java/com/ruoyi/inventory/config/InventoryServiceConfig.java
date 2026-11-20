package com.ruoyi.inventory.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import com.ruoyi.inventory.client.HttpInventoryClient;
import com.ruoyi.inventory.client.InventoryClient;

/**
 * 单机清册服务装配。
 *
 * @author ruoyi
 */
@Configuration
@EnableConfigurationProperties(InventoryProperties.class)
public class InventoryServiceConfig
{
    @Bean
    public InventoryClient inventoryClient(InventoryProperties properties)
    {
        return new HttpInventoryClient(properties);
    }
}

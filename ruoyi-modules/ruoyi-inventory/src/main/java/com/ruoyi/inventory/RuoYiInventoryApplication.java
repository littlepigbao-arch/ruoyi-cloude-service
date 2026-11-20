package com.ruoyi.inventory;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import com.ruoyi.common.security.annotation.EnableCustomConfig;
import com.ruoyi.common.security.annotation.EnableRyFeignClients;

/**
 * 单机清册接入服务
 *
 * 端口 9303；服务内路由 /v1/**，经网关 /inventory/v1/** StripPrefix=1。
 * 转发内网 8848 清册 Python 服务的 /api/v1/inventory/**（鉴权 X-API-Key 由服务端保管）。
 *
 * @author ruoyi
 */
@EnableCustomConfig
@EnableRyFeignClients
@SpringBootApplication
@MapperScan("com.ruoyi.inventory.mapper")
public class RuoYiInventoryApplication
{
    public static void main(String[] args)
    {
        SpringApplication.run(RuoYiInventoryApplication.class, args);
        System.out.println("(♥◠‿◠)ﾉﾞ  单机清册接入服务启动成功   ლ(´ڡ`ლ)ﾞ  \n" +
                " .-------.       ____     __        \n" +
                " |  _ _   \\      \\   \\   /  /    \n" +
                " | ( ' )  |       \\  _. /  '       \n" +
                " |(_ o _) /        _( )_ .'         \n" +
                " | (_,_).' __  ___(_ o _)'          \n" +
                " |  |\\ \\  |  ||   |(_,_)'         \n" +
                " |  | \\ `'   /|   `-'  /           \n" +
                " |  |  \\    /  \\      /           \n" +
                " ''-'   `'-'    `-..-'              ");
    }
}

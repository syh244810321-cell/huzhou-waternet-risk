package com.waternet.backend;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@MapperScan({"com.waternet.backend.mapper", "com.waternet.backend.auth.mapper"})
public class WaternetBackendApplication {

    public static void main(String[] args) {
        SpringApplication.run(WaternetBackendApplication.class, args);
    }
}

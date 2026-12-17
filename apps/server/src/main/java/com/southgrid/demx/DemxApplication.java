package com.southgrid.demx;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class DemxApplication {
    public static void main(String[] args) {
        SpringApplication.run(DemxApplication.class, args);
    }
}

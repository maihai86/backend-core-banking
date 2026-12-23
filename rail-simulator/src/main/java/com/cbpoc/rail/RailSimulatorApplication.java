package com.cbpoc.rail;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** A stand-in for NAPAS and the other bank. State is in memory: a restart forgets every transfer. */
@SpringBootApplication
public class RailSimulatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(RailSimulatorApplication.class, args);
    }
}

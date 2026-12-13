package com.example.assistant_service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

@SpringBootApplication
@EnableFeignClients
public class AssistantServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(AssistantServiceApplication.class, args);
	}

}

package com.aiops.governance.transformer;

import com.aiops.governance.transformer.adapter.BifrostGrokRouter.BifrostProperties;
import com.aiops.governance.transformer.model.AgentContracts.RefactorPolicy;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({RefactorPolicy.class, BifrostProperties.class})
public class AstCodeTransformerAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(AstCodeTransformerAgentApplication.class, args);
    }
}

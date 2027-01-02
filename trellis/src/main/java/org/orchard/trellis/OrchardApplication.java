package org.orchard.trellis;

import org.orchard.api.service.AcornProperties;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.woodshed.WoodshedSettings;
import org.orchard.trellis.config.GatewayAddress;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@SpringBootApplication(scanBasePackages = {
    "org.orchard.trellis",
    "org.orchard.api",
    "org.orchard.roots",
    "org.orchard.greenhouse"
})
@EnableConfigurationProperties({DevcontainerCliConfig.class, GatewayAddress.class, WoodshedSettings.class,
    AcornProperties.class})
@EntityScan("org.orchard.roots.entity")
@EnableJpaRepositories("org.orchard.roots.repository")
public class OrchardApplication {

    public static void main(String[] args) {
        System.out.println("""

             ██████╗ ██████╗  ██████╗██╗  ██╗ █████╗ ██████╗ ██████╗
            ██╔═══██╗██╔══██╗██╔════╝██║  ██║██╔══██╗██╔══██╗██╔══██╗
            ██║   ██║██████╔╝██║     ███████║███████║██████╔╝██║  ██║
            ██║   ██║██╔══██╗██║     ██╔══██║██╔══██║██╔══██╗██║  ██║
            ╚██████╔╝██║  ██║╚██████╗██║  ██║██║  ██║██║  ██║██████╔╝
             ╚═════╝ ╚═╝  ╚═╝ ╚═════╝╚═╝  ╚═╝╚═╝  ╚═╝╚═╝  ╚═╝╚═════╝

            Cloud Development Environments - Growing the Future of Code

            """);
        SpringApplication.run(OrchardApplication.class, args);
    }
}

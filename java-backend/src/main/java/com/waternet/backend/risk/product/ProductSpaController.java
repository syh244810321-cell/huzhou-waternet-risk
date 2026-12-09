package com.waternet.backend.risk.product;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class ProductSpaController {
  @GetMapping({
    "/",
    "/login",
    "/dashboard",
    "/screen",
    "/risk/**",
    "/knowledge/**",
    "/ai/**",
    "/system/**",
    "/device/**",
    "/devices/**",
    "/asset/**",
    "/dma/**",
    "/order/**",
    "/pressure/**",
    "/emergency/**",
    "/403",
    "/404"
  })
  public String index() {
    return "forward:/index.html";
  }
}

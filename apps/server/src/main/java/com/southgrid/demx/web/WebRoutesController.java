package com.southgrid.demx.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** SPA（React Router History 模式）路由转发到打包在 classpath:/static/index.html 的前端入口。 */
@Controller
public class WebRoutesController {
    @GetMapping({"/", "/login", "/hosts", "/hosts/{id:[0-9]+}", "/databases", "/databases/{id:[0-9]+}",
        "/alerts", "/alerts/{tab:rules|events}", "/system"})
    public String index() {
        return "forward:/index.html";
    }
}

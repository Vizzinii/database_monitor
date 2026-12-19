package com.southgrid.demx.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** SPA（React Router History 模式）路由转发到打包在 classpath:/static/index.html 的前端入口。 */
@Controller
public class WebRoutesController {
    @GetMapping({"/", "/login", "/hosts", "/hosts/{id:[0-9]+}", "/hosts/{id:[0-9]+}/commands",
        "/databases", "/databases/{id:[0-9]+}", "/processes", "/dashboard", "/alerts",
        "/alerts/{tab:templates|configs|silences|notify-channels|notify-records|rules|events}", "/system",
        "/system/users", "/system/roles", "/system/groups", "/system/audit", "/system/status",
        "/ops/inspect", "/ops/custom", "/ops/batch", "/ops/packages"})
    public String index() {
        return "forward:/index.html";
    }
}

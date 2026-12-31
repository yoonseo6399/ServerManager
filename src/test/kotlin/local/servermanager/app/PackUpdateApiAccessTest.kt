package local.servermanager

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.*
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.mock.web.*
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import java.nio.file.Path
import kotlin.io.path.*

/** The pack update API through the real security chain: role checks, CSRF, and the structured error body. */
class PackUpdateApiAccessTest {
    @TempDir lateinit var root:Path
    @Configuration @EnableWebMvc @EnableWebSecurity @Import(SecurityConfig::class,PackUpdateApi::class,Errors::class)
    class Web
    @Test fun `viewer cannot upload or apply, admin receives a sanitized structured reason`() {
        val manager=mock(ServerManager::class.java);`when`(manager.root).thenReturn(root.resolve("profile").createDirectories());manager.root.resolve("security").createDirectories()
        val updates=mock(PackUpdates::class.java)
        `when`(updates.apply(anyString(),any(PackUpdateRequest::class.java) ?: PackUpdateRequest("t","merge"))).thenThrow(PackStepException("SYNC_FAILED","PRECHECK","인계 실패 https://files.example.com/a/b.jar?token=SECRET at /Users/someone/runner/mods/a.jar"))
        AnnotationConfigWebApplicationContext().use {context->
            context.servletContext=MockServletContext();context.register(Web::class.java);context.addBeanFactoryPostProcessor {factory->factory.registerSingleton("manager",manager);factory.registerSingleton("updates",updates)};context.refresh()
            val store=context.getBean(AuthStore::class.java)
            val viewer=store.invitation(store.invite("Viewer",mapOf("server" to "VIEWER")))!!.userId
            val admin=store.invitation(store.invite("Admin",mapOf("server" to "ADMIN")))!!.userId
            val mvc=MockMvcBuilders.webAppContextSetup(context).apply<org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder>(springSecurity()).build()
            fun session()=MockHttpSession().also {it.setAttribute("sm.epoch",0);it.setAttribute("sm.started",System.currentTimeMillis())}
            val pack=MockMultipartFile("file","update.mrpack","application/zip","x".toByteArray())
            mvc.perform(multipart("/api/instances/server/pack-update/preview").file(pack).with(user(viewer)).session(session()).with(csrf())).andExpect(status().isForbidden)
            mvc.perform(post("/api/instances/server/pack-update").with(user(viewer)).session(session()).with(csrf()).contentType("application/json").content("""{"token":"t","mode":"merge"}""")).andExpect(status().isForbidden)
            mvc.perform(post("/api/instances/server/pack-update").with(user(admin)).session(session()).contentType("application/json").content("""{"token":"t","mode":"merge"}""")).andExpect(status().isForbidden) // CSRF still required
            mvc.perform(post("/api/instances/other/pack-update").with(user(admin)).session(session()).with(csrf()).contentType("application/json").content("""{"token":"t","mode":"merge"}""")).andExpect(status().isForbidden)
            mvc.perform(post("/api/instances/server/pack-update").with(user(admin)).session(session()).with(csrf()).contentType("application/json").content("""{"token":"t","mode":"merge"}"""))
                .andExpect(status().isConflict).andExpect(jsonPath("$.code").value("SYNC_FAILED")).andExpect(jsonPath("$.step").value("PRECHECK"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(org.hamcrest.Matchers.containsString("files.example.com"),org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("SECRET")),org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/Users/someone")))))
            mvc.perform(multipart("/api/instances/server/pack-update/preview").file(MockMultipartFile("file","notes.txt","text/plain","x".toByteArray())).with(user(admin)).session(session()).with(csrf()))
                .andExpect(status().isBadRequest).andExpect(jsonPath("$.code").value("PACK_INVALID"))
            verify(updates,never()).preview(anyString(),any(java.io.InputStream::class.java) ?: "".byteInputStream())
        }
    }
}

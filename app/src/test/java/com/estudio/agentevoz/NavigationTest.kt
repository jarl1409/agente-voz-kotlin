package com.estudio.agentevoz

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NavigationTest : Phone, LlmProvider {
    private val profile = Element("Perfil", "tab", profileTab = true)
    private var active = Screen("launcher", 0, emptyList())
    private var afterLaunch = Screen(INSTAGRAM, 1, listOf(profile))
    private var installed = listOf(App("Instagram", INSTAGRAM), App("WhatsApp", WHATSAPP))
    private var contacts: List<Element>? = listOf(
        Element("María Rodríguez", "11"), Element("María López", "12"), Element("Ana Pérez", "13")
    )
    private val actions = mutableListOf<Action>()
    private val agent = AgentOrchestrator(this, this)

    override fun apps() = installed
    override fun screen() = active
    override fun whatsappContacts(name: String) = contacts?.let { ContactResolver.matches(name, it) }
    override fun phoneContacts(name: String) = contacts?.filter {
        ContactResolver.matches(name, listOf(it.copy(label = it.label.substringBefore(", termina en ")))).isNotEmpty()
    }
    override fun execute(action: Action, expected: Screen, stillValid: () -> Boolean): Boolean {
        if (expected != active || !stillValid()) return false
        if (action.command.kind == Kind.WHATSAPP_CHAT && action.contacts != whatsappContacts(action.command.target)) return false
        actions += action
        if (action.id == INSTAGRAM) active = afterLaunch
        return true
    }

    override suspend fun interpret(text: String, screen: String, explain: Boolean): Command? =
        error("La navegación no debe consultar al modelo")

    private fun say(text: String) = runBlocking { agent.respond(text).text }

    @Test fun naturalChatPhrases() {
        listOf("Abre el chat de María en WhatsApp", "Quiero hablar con María por WhatsApp",
            "Abre un chat de WhatsApp con María", "Abre el chat de WhatsApp de María",
            "¿Me puedes abrir el chat con María?", "Quiero que me abras la conversación con María en WhatsApp",
            "Me gustaría chatear por WhatsApp con María", "Busca a María en WhatsApp",
            "Abre WhatsApp y abre el chat de María", "En WhatsApp abre el chat de María",
            "Por favor, ábreme el chat de María en Whats App").forEach {
            assertEquals(it, Command(Kind.WHATSAPP_CHAT, "maria"), LocalCommandProcessor.parse(it))
        }
    }

    @Test fun naturalProfilePhrases() {
        listOf("Llévame a mi perfil de Instagram", "Quiero ir a mi perfil de Instagram",
            "¿Me puedes mostrar mi perfil en Instagram?", "Quiero que me lleves a mi perfil de Instagram",
            "Abre Instagram y ve a mi perfil", "En Instagram abre mi perfil").forEach {
            assertEquals(it, Kind.INSTAGRAM_PROFILE, LocalCommandProcessor.parse(it)?.kind)
        }
    }

    @Test fun singleContactFromLauncher() {
        say("Abre el chat de Ana Pérez en WhatsApp")
        assertEquals(Kind.WHATSAPP_CHAT, actions.single().command.kind)
        assertEquals("13", actions.single().id)
    }

    @Test fun askNameThenSurname() {
        assertTrue(say("Quiero abrir un chat de WhatsApp").contains("Con quién"))
        assertTrue(say("Con María").contains("María López"))
        assertTrue(actions.isEmpty())
        say("La segunda")
        assertEquals("12", actions.single().id)
    }

    @Test fun changedContactsCannotAuthorizeNewDestination() {
        say("Abre el chat de María en WhatsApp")
        contacts = contacts!!.drop(1)
        say("López")
        assertTrue(actions.isEmpty())
    }

    @Test fun cannotChooseByMessagePreview() {
        active = Screen(WHATSAPP, 3, listOf(Element("María", "fake")))
        say("Quiero hablar con María")
        assertTrue(actions.isEmpty())
        say("Cancelar")
        assertNull(agent.state.pending)
    }

    @Test fun missingPermissionAndUnknownName() {
        assertTrue(say("Abre el chat de Silvia en WhatsApp").contains("No encontré"))
        contacts = null
        assertTrue(say("Abre el chat de Ana en WhatsApp").contains("Permitir contactos"))
        assertTrue(actions.isEmpty())
    }

    @Test fun instagramFromAnotherApp() {
        say("Quiero ir a mi perfil de Instagram")
        assertEquals(listOf(INSTAGRAM, "tab"), actions.map { it.id })
    }

    @Test fun instagramAlreadyOpen() {
        active = afterLaunch
        say("Llévame a mi perfil")
        assertEquals("tab", actions.single().id)
    }

    @Test fun alreadySelected() {
        active = afterLaunch.copy(elements = listOf(profile.copy(selected = true)))
        assertTrue(say("Mi perfil de Instagram").contains("Ya estás"))
        assertTrue(actions.isEmpty())
    }

    @Test fun rejectsFakeOrAmbiguousTabs() {
        assertNull(ActionValidator.profileTab(afterLaunch.copy(elements = listOf(Element("Perfil", "story")))))
        assertNull(ActionValidator.profileTab(afterLaunch.copy(elements = listOf(profile, profile.copy(path = "other")))))
        assertNull(ActionValidator.profileTab(afterLaunch.copy(app = "otro")))
        assertNull(ActionValidator.profileTab(afterLaunch.copy(protected = true)))
        assertNull(ActionValidator.profileTab(afterLaunch.copy(complete = false)))
    }

    @Test fun interruptedLaunch() {
        afterLaunch = afterLaunch.copy(app = "otra.app")
        say("Abre mi perfil en Instagram")
        assertEquals(Kind.OPEN_APP, actions.single().command.kind)
    }

    @Test fun neverGeneratedByModel() {
        for (intent in listOf("profile_tab", "instagram_profile", "whatsapp_chat")) {
            assertNull(IntentParser.parse("""{"intent":"$intent"}"""))
        }
    }

    @Test fun absentApps() {
        installed = emptyList()
        say("Llévame a mi perfil de Instagram")
        say("Abre el chat de María en WhatsApp")
        assertTrue(actions.isEmpty())
    }

    @Test fun phoneCallIsPreparedOnlyAfterConfirmation() {
        say("Quiero que llames a María")
        assertTrue(say("Rodríguez").contains("llamada"))
        assertTrue(actions.isEmpty())
        say("sí")
        assertEquals(Kind.DIAL_CONTACT, actions.single().command.kind)
        assertEquals("11", actions.single().id)
    }

    @Test fun cancelCall() {
        say("Llama a Ana")
        say("No")
        say("Sí")
        assertTrue(actions.isEmpty())
    }

    @Test fun directionsRequireConfirmation() {
        say("¿Cómo llego al Hospital Central?")
        assertTrue(actions.isEmpty())
        say("Confirmo")
        assertEquals(Command(Kind.DIRECTIONS, "hospital central"), actions.single().command)
    }

    @Test fun searchByVoiceInTwoTurns() {
        assertTrue(say("Busca en YouTube").contains("Qué busco"))
        say("Recetas de arroz")
        assertTrue(actions.isEmpty())
        say("Sí")
        assertEquals(Command(Kind.YOUTUBE_SEARCH, "recetas de arroz"), actions.single().command)
    }

    @Test fun namedSearch() {
        assertEquals(Command(Kind.MAP_SEARCH, "farmacias cercanas"),
            LocalCommandProcessor.parse("Busca farmacias cercanas en Google Maps"))
        assertEquals(Command(Kind.YOUTUBE_SEARCH, "recetas"),
            LocalCommandProcessor.parse("Ponme recetas en YouTube"))
    }

    @Test fun dailyDestinations() {
        mapOf("Qué tengo hoy" to Kind.CALENDAR, "Muéstrame mis alarmas" to Kind.ALARMS,
            "Abre los ajustes de wifi" to Kind.WIFI, "Abre Bluetooth" to Kind.BLUETOOTH,
            "Muéstrame el volumen" to Kind.SOUND, "Abre el brillo" to Kind.DISPLAY).forEach { (request, expected) ->
            say(request)
            assertEquals(request, expected, actions.last().command.kind)
        }
    }

    @Test fun duplicatedPhoneRowsShareOneDestination() {
        val first = Element("Ana", "1")
        val options = ContactResolver.dialOptions(listOf(first to "+573000001234",
            first.copy(path = "2") to "+573000001234"))
        assertEquals(listOf(first), options)
    }

    @Test fun differentNumbersRequireSelectionAndConfirmation() {
        val first = Element("Ana", "1")
        contacts = ContactResolver.dialOptions(listOf(first to "+573000001234",
            first.copy(path = "2") to "+573000004567"))
        // La consulta Android filtra el nombre antes de añadir la terminación.
        val options = contacts!!
        assertEquals("2", ContactResolver.choose("termina en 567", options)?.path)
        assertNull(ContactResolver.choose("Ana", options))
        assertFalse(options.toString().contains("5730000"))
        assertTrue(say("Llama a Ana").contains("234"))
        assertTrue(say("la segunda").contains("567"))
        assertTrue(actions.isEmpty())
        say("Sí")
        assertEquals("2", actions.single().id)
    }

    @Test fun asksForSurnameInsteadOfChoosingAmongMany() {
        contacts = listOf("López", "García", "Ruiz", "Ortiz").mapIndexed { i, name -> Element("Ana $name", "$i") }
        assertTrue(say("Llama a Ana").contains("apellido"))
        assertTrue(say("Ruiz").contains("Ana Ruiz"))
        assertTrue(actions.isEmpty())
        say("Sí")
        assertEquals("2", actions.single().id)
    }

    @Test fun backVariationsRemainExplicit() {
        listOf("Quiero volver atrás", "Retrocede", "Ve a la pantalla anterior", "Devuélvete un paso atrás",
            "Regresa a donde estaba", "Llévame a la página anterior").forEach {
            assertEquals(it, Kind.BACK, LocalCommandProcessor.parse(it)?.kind)
        }
        listOf("No vuelvas atrás", "Vuelve atrás y llama", "Qué significa atrás").forEach {
            assertNotEquals(Kind.BACK, LocalCommandProcessor.parse(it)?.kind)
        }
    }

    @Test fun recognizesOnlyProfileControls() {
        assertTrue(ActionValidator.isProfileControl("tab_profile", false, ""))
        assertTrue(ActionValidator.isProfileControl("", true, "Perfil, pestaña 5 de 5"))
        assertTrue(ActionValidator.isProfileControl("", false, "Profile, tab 5 of 5"))
        assertFalse(ActionValidator.isProfileControl("", false, "", "Perfil, pestaña 5 de 5"))
        assertFalse(ActionValidator.isProfileControl("post", false, "Perfil"))
        assertFalse(ActionValidator.isProfileControl("", true, "Editar perfil"))
    }
}

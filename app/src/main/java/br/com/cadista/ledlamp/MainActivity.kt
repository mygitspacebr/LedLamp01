package br.com.cadista.ledlamp

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {

    private data class FoundDevice(
        val device: BluetoothDevice,
        val name: String,
        val rssi: Int,
        val services: List<UUID>,
        val score: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, FoundDevice>()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var connectedName: String? = null
    private var servicesDiscovered = false
    private var discoverAttempts = 0

    private lateinit var statusView: TextView
    private lateinit var devicesLayout: LinearLayout
    private lateinit var logView: TextView
    private lateinit var scanButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var effectIdView: TextView
    private lateinit var favoritesView: TextView
    private var currentEffectId = 1
    private var selectedHue = 0
    private var selectedColorName = "Vermelho"
    private var trailLevel = 1
    private val favoriteEffects = sortedSetOf<Int>()

    private data class ScheduleState(
        var enabled: Boolean = false,
        var hour: Int = 0,
        var minute: Int = 0,
        var dayMask: Int = 0
    )

    private val scheduleOn = ScheduleState()
    private val scheduleOff = ScheduleState()
    private lateinit var scheduleOnSwitch: Switch
    private lateinit var scheduleOffSwitch: Switch
    private lateinit var scheduleOnTimeButton: Button
    private lateinit var scheduleOffTimeButton: Button
    private val scheduleOnDayButtons = mutableListOf<Button>()
    private val scheduleOffDayButtons = mutableListOf<Button>()
    private var updatingScheduleUi = false
    private lateinit var scheduleStatusView: TextView
    private lateinit var scheduleProgress: ProgressBar
    private var scheduleCountdown: Runnable? = null

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val address = device.address ?: return
            val advertisedName = result.scanRecord?.deviceName
            val name = advertisedName ?: safeDeviceName(device) ?: "(sem nome)"
            val services = result.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
            val score = scoreDevice(name, services)
            val previous = found[address]
            if (previous == null || result.rssi > previous.rssi) {
                found[address] = FoundDevice(device, name, result.rssi, services, score)
                renderDevices()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scanButton.text = "Procurar fita"
            log("A busca Bluetooth falhou (código $errorCode).")
            setStatus("Busca falhou. Verifique o Bluetooth e tente novamente.")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            runOnUiThread {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        log("Conectado (status $status). Procurando serviços…")
                        setStatus("Conectado a ${connectedName ?: "fita"}. Procurando serviços…")
                        disconnectButton.isEnabled = true
                        servicesDiscovered = false
                        discoverAttempts = 0
                        discoverServicesWithRetry(gatt)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        log("Desconectado (status $status).")
                        setStatus("Desconectado.")
                        writeCharacteristic = null
                        servicesDiscovered = false
                        writing = false
                        writeQueue.clear()
                        disconnectButton.isEnabled = false
                        if (this@MainActivity.gatt === gatt) {
                            this@MainActivity.gatt = null
                        }
                        gatt.close()
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            runOnUiThread {
                servicesDiscovered = true
                log("Serviços descobertos (status $status):")
                var fallback: BluetoothGattCharacteristic? = null
                for (service in gatt.services) {
                    log("  Serviço ${shortUuid(service.uuid)}")
                    for (characteristic in service.characteristics) {
                        log(
                            "    Característica ${shortUuid(characteristic.uuid)} " +
                                "propriedades=${characteristic.properties}"
                        )
                        val writable =
                            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                                characteristic.properties and
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                        if (writable && fallback == null) fallback = characteristic
                        if (characteristic.uuid == UUID_FFF3) {
                            writeCharacteristic = characteristic
                        }
                        if (characteristic.uuid == UUID_FFF4) {
                            enableNotifications(gatt, characteristic)
                        }
                    }
                }
                if (writeCharacteristic == null) writeCharacteristic = fallback
                val chosen = writeCharacteristic
                if (chosen == null) {
                    setStatus("Conectado, mas nenhuma característica de escrita foi encontrada.")
                    log("Nenhuma característica gravável encontrada.")
                } else {
                    setStatus("Conectado e pronto para testar.")
                    log("Comandos serão enviados para ${shortUuid(chosen.uuid)}.")
                    Toast.makeText(this@MainActivity, "Fita conectada", Toast.LENGTH_SHORT).show()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            runOnUiThread {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Escrita retornou status $status.")
                }
                writing = false
                handler.postDelayed({ drainWriteQueue() }, 60)
            }
        }

        // Android 12 e anteriores chamam esta versão de dois argumentos.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            runOnUiThread {
                log("Resposta ${shortUuid(characteristic.uuid)}: ${value.toHex()}")
                handleScheduleReply(value)
            }
        }

        // Android 13 e posteriores chamam esta versão com o valor separado.
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            runOnUiThread {
                log("Resposta ${shortUuid(characteristic.uuid)}: ${value.toHex()}")
                handleScheduleReply(value)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ledtestes", Context.MODE_PRIVATE)
        currentEffectId = prefs.getInt("currentEffectId", 1)
        favoriteEffects.addAll(
            prefs.getString("favoriteEffects", "")!!
                .split(",").mapNotNull { it.trim().toIntOrNull() }
        )
        loadScheduleState()
        buildUi()
        log("LED Lamp v1.7 — fita de 66 LEDs.")
        log("Feche o MR Star antes de conectar, pois a fita aceita uma conexão por vez.")
        ensurePermissions()
    }

    override fun onDestroy() {
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }

        root.addView(TextView(this).apply {
            text = "LED Lamp"
            textSize = 30f
            setTextColor(Color.rgb(27, 94, 32))
            gravity = Gravity.CENTER
        }, matchWrap())

        root.addView(TextView(this).apply {
            text = "Controle da fita de 66 LEDs (barrigas 8/11/14), sem PIN nem senha."
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }, matchWrap())

        statusView = TextView(this).apply {
            text = "Pronto para procurar a fita."
            textSize = 17f
            setTextColor(Color.rgb(27, 94, 32))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(232, 245, 233))
        }
        root.addView(statusView, matchWrap(bottom = 12))

        val topButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        scanButton = Button(this).apply {
            text = "Procurar fita"
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        disconnectButton = Button(this).apply {
            text = "Desconectar"
            isEnabled = false
            setOnClickListener { disconnect() }
        }
        topButtons.addView(scanButton, weighted())
        topButtons.addView(disconnectButton, weighted())
        root.addView(topButtons, matchWrap(bottom = 8))

        root.addView(sectionTitle("Aparelhos encontrados"))
        devicesLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(devicesLayout, matchWrap(bottom = 12))
        renderDevices()

        val pageMain = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pageExplorer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        val pageSchedule = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabRow.addView(Button(this).apply {
            text = "Principal"
            setOnClickListener {
                pageMain.visibility = android.view.View.VISIBLE
                pageExplorer.visibility = android.view.View.GONE
                pageSchedule.visibility = android.view.View.GONE
            }
        }, weighted())
        tabRow.addView(Button(this).apply {
            text = "Explorador de efeitos"
            setOnClickListener {
                pageMain.visibility = android.view.View.GONE
                pageExplorer.visibility = android.view.View.VISIBLE
                pageSchedule.visibility = android.view.View.GONE
            }
        }, weighted())
        tabRow.addView(Button(this).apply {
            text = "Agendamento"
            setOnClickListener {
                pageMain.visibility = android.view.View.GONE
                pageExplorer.visibility = android.view.View.GONE
                pageSchedule.visibility = android.view.View.VISIBLE
                querySchedules()
            }
        }, weighted())
        root.addView(tabRow, matchWrap(bottom = 8))

        pageMain.addView(sectionTitle("Ligar / desligar"))
        val powerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        powerRow.addView(Button(this).apply {
            text = "Ligar"
            setOnClickListener { sendPower(true) }
        }, weighted())
        powerRow.addView(Button(this).apply {
            text = "Desligar"
            setOnClickListener { sendPower(false) }
        }, weighted())
        pageMain.addView(powerRow, matchWrap(bottom = 6))

        pageMain.addView(sectionTitle("Cor fixa"))
        val colors = listOf(
            "Vermelho" to 0,
            "Verde" to 120,
            "Azul" to 240,
            "Amarelo" to 60,
            "Ciano" to 180,
            "Magenta" to 300
        )
        var colorRow: LinearLayout? = null
        colors.forEachIndexed { index, (label, hue) ->
            if (index % 3 == 0) {
                colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pageMain.addView(colorRow, matchWrap(bottom = 4))
            }
            colorRow?.addView(Button(this).apply {
                text = label
                setOnClickListener { selectedHue = hue; selectedColorName = label; sendColor(hue, 1000) }
            }, weighted())
        }
        pageMain.addView(Button(this).apply {
            text = "Branco"
            setOnClickListener { selectedHue = -1; selectedColorName = "Branco"; sendColor(0, 0) }
        }, matchWrap(bottom = 8))

        pageMain.addView(sliderLabel("Brilho"))
        pageMain.addView(SeekBar(this).apply {
            max = 100
            progress = 80
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendBrightness(seekBar?.progress ?: 80)
                }
            })
        }, matchWrap(bottom = 8))

        pageMain.addView(sectionTitle("Efeitos do simulador"))
        pageMain.addView(TextView(this).apply {
            text = "Estes botões chamam o efeito interno mais próximo do simulador. " +
                "O desenho exato pixel a pixel (super-máquina sincronizado nas três " +
                "barrigas e letreiro) ainda não foi comprovado neste controlador."
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
        }, matchWrap())
        val simEffects = listOf<Pair<String, () -> Unit>>(
            "Super-máquina" to { sendSuperMachineEffect() },
            "Cometa" to { sendCometEffect() },
            "Correndo" to { sendRunningEffect() },
            "Água correndo" to { applyEffect(55) },
            "Abrir/fechar centro-bordas" to { sendOpenCloseEffect() },
            "Arco-íris" to { applyEffect(91) },
            "Estrelas" to { applyEffect(26) },
            "Fogo/vela" to { applyEffect(45) },
            "Barra de progresso" to { applyEffect(29) },
            "Letreiro FELIZ NATAL" to {
                Toast.makeText(this, "Letreiro ainda não comprovado neste controlador", Toast.LENGTH_LONG).show()
                log("Letreiro: depende de controle pixel a pixel, ainda não comprovado neste controlador.")
            }
        )
        var simRow: LinearLayout? = null
        simEffects.forEachIndexed { index, (label, action) ->
            if (index % 2 == 0) {
                simRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pageMain.addView(simRow, matchWrap(bottom = 4))
            }
            simRow?.addView(Button(this).apply {
                text = label
                setOnClickListener { action() }
            }, weighted())
        }
        pageMain.addView(sliderLabel("Rastro do cometa"))
        val trailRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Curto" to 0, "Médio" to 1, "Longo" to 2).forEach { (label, level) ->
            trailRow.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    trailLevel = level
                    log("Rastro do cometa: $label. Toque em Cometa para aplicar.")
                }
            }, weighted())
        }
        pageMain.addView(trailRow, matchWrap(bottom = 4))
        pageMain.addView(sliderLabel("Velocidade do efeito"))
        pageMain.addView(SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendSpeed(seekBar?.progress ?: 50)
                }
            })
        }, matchWrap(bottom = 4))
        pageMain.addView(Switch(this).apply {
            text = "Vista de fora (inverte a direção)"
            textSize = 16f
            setOnCheckedChangeListener { _, checked -> sendReverse(checked) }
        }, matchWrap(bottom = 8))

        pageMain.addView(sectionTitle("Microfone da fita"))
        pageMain.addView(TextView(this).apply {
            text = "Com o microfone ligado, os LEDs acendem em sequência a partir do " +
                "módulo BT conforme a intensidade do som, como um medidor de volume."
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
        }, matchWrap())
        val micRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        micRow.addView(Button(this).apply {
            text = "Ligar microfone"
            setOnClickListener { sendMicMode(true) }
        }, weighted())
        micRow.addView(Button(this).apply {
            text = "Desligar microfone"
            setOnClickListener { sendMicMode(false) }
        }, weighted())
        pageMain.addView(micRow, matchWrap(bottom = 4))
        pageMain.addView(sliderLabel("Sensibilidade do microfone"))
        pageMain.addView(SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendMicSensitivity(seekBar?.progress ?: 50)
                }
            })
        }, matchWrap(bottom = 8))

        pageMain.addView(Button(this).apply {
            text = "Sequência acende e apaga (experimental)"
            setOnClickListener { runSequenceExperiment() }
        }, matchWrap(bottom = 8))
        pageMain.addView(TextView(this).apply {
            text = "Experimento: usa o microfone da fita variando a sensibilidade " +
                "devagar, para tentar acender os LEDs em sequência a partir do módulo " +
                "BT e depois apagá-los na ordem inversa. Funciona melhor com um som " +
                "constante por perto, como uma música tocando."
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
        }, matchWrap())

        pageSchedule.addView(sectionTitle("Ligar e desligar automaticamente"))
        pageSchedule.addView(TextView(this).apply {
            text = "Escolha a hora e os dias da semana, ligue a chave de cada " +
                "agendamento e toque em “Salvar na fita”. O relógio do celular " +
                "é enviado junto, para a fita saber a hora atual."
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
        }, matchWrap())
        scheduleStatusView = TextView(this).apply {
            text = "Nenhum agendamento enviado nesta sessão."
            textSize = 17f
            setTextColor(Color.rgb(27, 94, 32))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.rgb(232, 245, 233))
        }
        pageSchedule.addView(scheduleStatusView, matchWrap(bottom = 6))
        scheduleProgress = ProgressBar(this).apply {
            visibility = android.view.View.GONE
        }
        pageSchedule.addView(scheduleProgress, matchWrap(bottom = 10))
        buildScheduleCard(pageSchedule, true)
        buildScheduleCard(pageSchedule, false)
        pageSchedule.addView(Button(this).apply {
            text = "Salvar agendamento na fita"
            setOnClickListener { saveSchedulesToStrip() }
        }, matchWrap(bottom = 6))
        pageSchedule.addView(TextView(this).apply {
            text = "A fita precisa continuar ligada na energia (USB/fonte) para " +
                "o agendamento funcionar. Se faltar energia, conecte de novo e " +
                "salve outra vez para acertar o relógio dela."
            textSize = 14f
            setPadding(0, dp(2), 0, dp(8))
        }, matchWrap())
        updateScheduleUi()

        pageExplorer.addView(sectionTitle("Efeitos internos"))
        val effects = listOf(
            "Automático" to 0x01,
            "Água 7 cores" to 0x37,
            "Rastro vermelho" to 0x4D,
            "Correndo vermelho" to 0x54,
            "Abrir/fechar" to 0x23,
            "Simfonia" to 0x02
        )
        var effectRow: LinearLayout? = null
        effects.forEachIndexed { index, (label, effectId) ->
            if (index % 2 == 0) {
                effectRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pageExplorer.addView(effectRow, matchWrap(bottom = 4))
            }
            effectRow?.addView(Button(this).apply {
                text = label
                setOnClickListener { sendEffect(effectId) }
            }, weighted())
        }

        pageExplorer.addView(sectionTitle("Mapear efeitos (um por um)"))
        effectIdView = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(27, 94, 32))
            setPadding(0, dp(4), 0, dp(4))
        }
        pageExplorer.addView(effectIdView, matchWrap())
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        navRow.addView(Button(this).apply {
            text = "−10"
            setOnClickListener { stepEffect(-10) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "◀ Anterior"
            setOnClickListener { stepEffect(-1) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "Próximo ▶"
            setOnClickListener { stepEffect(1) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "+10"
            setOnClickListener { stepEffect(10) }
        }, weighted())
        pageExplorer.addView(navRow, matchWrap(bottom = 4))
        val favRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        favRow.addView(Button(this).apply {
            text = "Repetir este efeito"
            setOnClickListener { applyEffect(currentEffectId) }
        }, weighted())
        favRow.addView(Button(this).apply {
            text = "★ Favorito"
            setOnClickListener { toggleFavorite() }
        }, weighted())
        pageExplorer.addView(favRow, matchWrap(bottom = 4))
        favoritesView = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(2), 0, dp(6))
        }
        pageExplorer.addView(favoritesView, matchWrap())
        updateEffectExplorer()

        pageExplorer.addView(sliderLabel("Velocidade do efeito"))
        pageExplorer.addView(SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendSpeed(seekBar?.progress ?: 50)
                }
            })
        }, matchWrap(bottom = 4))

        pageExplorer.addView(Switch(this).apply {
            text = "Inverter direção do efeito"
            textSize = 16f
            setOnCheckedChangeListener { _, checked -> sendReverse(checked) }
        }, matchWrap(bottom = 8))

        pageExplorer.addView(Button(this).apply {
            text = "Definir quantidade: 66 LEDs"
            setOnClickListener { sendLedCount(66) }
        }, matchWrap(bottom = 14))

        pageExplorer.addView(sectionTitle("Registro"))
        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.rgb(245, 245, 245))
        }
        pageExplorer.addView(logView, matchWrap(bottom = 8))

        pageExplorer.addView(Button(this).apply {
            text = "Compartilhar registro"
            setOnClickListener { shareLog() }
        }, matchWrap())

        root.addView(pageMain, matchWrap())
        root.addView(pageExplorer, matchWrap())
        root.addView(pageSchedule, matchWrap())
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun startScan() {
        if (!ensurePermissions()) return
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null) {
            setStatus("Este aparelho não tem Bluetooth LE.")
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            setStatus("Ligue o Bluetooth e tente novamente.")
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        if (Build.VERSION.SDK_INT <= 30 && !isLocationEnabled()) {
            setStatus("No Android 11, ligue também a localização para procurar aparelhos BLE.")
            log("Localização desligada: a busca BLE pode não encontrar a fita.")
        }
        val scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            setStatus("Busca Bluetooth LE indisponível.")
            return
        }
        found.clear()
        renderDevices()
        scanning = true
        scanButton.text = "Parar busca"
        setStatus("Procurando por 15 segundos…")
        log("Busca iniciada.")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            scanning = false
            scanButton.text = "Procurar fita"
            log("Permissão negada ao iniciar a busca: ${e.message}")
            ensurePermissions()
            return
        }
        handler.postDelayed({
            if (scanning) {
                stopScan()
                setStatus("Busca terminada. Toque no aparelho provável para conectar.")
            }
        }, 15_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        if (::scanButton.isInitialized) scanButton.text = "Procurar fita"
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
            // Sem permissão não há busca ativa para parar.
        }
        log("Busca parada. ${found.size} aparelho(s) encontrado(s).")
    }

    private fun renderDevices() {
        if (!::devicesLayout.isInitialized) return
        devicesLayout.removeAllViews()
        if (found.isEmpty()) {
            devicesLayout.addView(TextView(this).apply {
                text = "Nenhum aparelho ainda. Toque em “Procurar fita”."
                textSize = 15f
                setPadding(0, dp(4), 0, dp(4))
            }, matchWrap())
            return
        }
        val sorted = found.values.sortedWith(
            compareByDescending<FoundDevice> { it.score }.thenByDescending { it.rssi }
        )
        for (item in sorted) {
            val likely = if (item.score > 0) "★ provável fita\n" else ""
            val servicesText = if (item.services.isEmpty()) {
                "serviços não anunciados"
            } else {
                "serviços: " + item.services.joinToString { shortUuid(it) }
            }
            devicesLayout.addView(Button(this).apply {
                text = "$likely${item.name}\n${item.device.address} · sinal ${item.rssi} dBm\n$servicesText"
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { connect(item) }
            }, matchWrap(bottom = 6))
        }
    }

    private fun discoverServicesWithRetry(gatt: BluetoothGatt) {
        if (servicesDiscovered || this.gatt !== gatt) return
        discoverAttempts++
        val started = try {
            gatt.discoverServices()
        } catch (e: SecurityException) {
            log("Permissão negada ao procurar serviços: ${e.message}")
            false
        }
        log("Procurando serviços (tentativa $discoverAttempts, início aceito: $started)…")
        if (discoverAttempts < 4) {
            handler.postDelayed({ discoverServicesWithRetry(gatt) }, 3_000)
        } else {
            handler.postDelayed({
                if (!servicesDiscovered && this.gatt === gatt) {
                    setStatus("Conectado, mas a fita não respondeu à procura de serviços.")
                    log("A fita não respondeu à procura de serviços após $discoverAttempts tentativas.")
                    log("Desligue e ligue a fita da tomada/USB, feche o MR Star e tente de novo.")
                }
            }, 3_000)
        }
    }

    private fun connect(item: FoundDevice) {
        if (!ensurePermissions()) return
        stopScan()
        disconnect(closeOnly = true)
        connectedName = item.name
        setStatus("Conectando a ${item.name}…")
        log("Conectando a ${item.name} (${item.device.address}).")
        try {
            gatt = item.device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            log("Permissão negada ao conectar: ${e.message}")
            ensurePermissions()
        }
    }

    private fun disconnect(closeOnly: Boolean = false) {
        val current = gatt ?: return
        try {
            current.disconnect()
        } catch (_: SecurityException) {
            // Ignora: o fechamento abaixo continua.
        }
        if (closeOnly) {
            current.close()
            gatt = null
            writeCharacteristic = null
        }
    }

    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        try {
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(UUID_CCCD) ?: return
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        } catch (e: SecurityException) {
            log("Não foi possível ativar notificações: ${e.message}")
        }
    }

    private fun stepEffect(delta: Int) {
        applyEffect((currentEffectId + delta).coerceIn(0, 255))
    }

    private fun applyEffect(id: Int) {
        currentEffectId = id
        saveExplorerState()
        updateEffectExplorer()
        sendEffect(id)
    }

    private fun toggleFavorite() {
        if (favoriteEffects.contains(currentEffectId)) {
            favoriteEffects.remove(currentEffectId)
            log("Efeito $currentEffectId removido dos favoritos.")
        } else {
            favoriteEffects.add(currentEffectId)
            log("★ Efeito $currentEffectId marcado como favorito.")
        }
        saveExplorerState()
        updateEffectExplorer()
    }

    private fun saveExplorerState() {
        getSharedPreferences("ledtestes", Context.MODE_PRIVATE).edit()
            .putInt("currentEffectId", currentEffectId)
            .putString("favoriteEffects", favoriteEffects.joinToString(","))
            .apply()
    }

    private fun updateEffectExplorer() {
        if (::effectIdView.isInitialized) {
            val star = if (favoriteEffects.contains(currentEffectId)) " ★" else ""
            effectIdView.text =
                "Efeito $currentEffectId  (0x${currentEffectId.toString(16).uppercase(Locale.US)})$star\n" +
                    knownEffectName(currentEffectId)
        }
        if (::favoritesView.isInitialized) {
            favoritesView.text = if (favoriteEffects.isEmpty()) {
                "Favoritos: nenhum ainda. Percorra com Anterior/Próximo e marque os que gostar."
            } else {
                "Favoritos: " + favoriteEffects.joinToString(", ")
            }
        }
    }

    private fun colorIndex(): Int = when (selectedHue) {
        0 -> 0; 120 -> 1; 240 -> 2; 60 -> 3; 180 -> 4; 300 -> 5; else -> 6
    }

    private fun sendSuperMachineEffect() {
        // Ponto de luz caminhando: família "Correndo", mais rápida.
        val id = 84 + colorIndex()
        log("Super-máquina ($selectedColorName) → efeito interno $id, velocidade 80.")
        sendSpeed(80)
        applyEffect(id)
    }

    private fun sendCometEffect() {
        // Cabeça com cauda: família "Rastro" (ou água correndo no rastro longo), mais lenta.
        val id = when (trailLevel) {
            0 -> 84 + colorIndex()
            2 -> 55
            else -> 76 + colorIndex()
        }
        log("Cometa ($selectedColorName) → efeito interno $id, velocidade 40.")
        sendSpeed(40)
        applyEffect(id)
    }

    private fun sendRunningEffect() {
        // Fluxo contínuo de cores: família "Água correndo".
        val id = 55 + (colorIndex() % 8)
        log("Correndo ($selectedColorName) → efeito interno $id, velocidade 60.")
        sendSpeed(60)
        applyEffect(id)
    }

    private fun sendOpenCloseEffect() {
        val id = 38 + colorIndex()
        log("Abrir/fechar centro-bordas ($selectedColorName) → efeito interno $id.")
        applyEffect(id)
    }

    private fun knownEffectName(id: Int): String = when (id) {
        1 -> "Automático"; 2 -> "Sinfonia"; 3 -> "Energia colorida"; 4 -> "Saltos coloridos"
        7 -> "Estrobo 7 cores"; 10 -> "Gradiente 7 cores"
        26 -> "Tremulação colorida"; 27 -> "Tremulação RGB"
        29 -> "Pincelada colorida"; 30 -> "Pincelada RGB"; 31 -> "Pincelada amarelo-ciano-roxo"
        32 -> "Pincelada fechar/puxar"
        in 35..44 -> "Abrir/fechar " + listOf("7 cores","RGB","amarelo-ciano-roxo","vermelho","verde","azul","amarelo","ciano","roxo","branco")[id - 35]
        in 45..54 -> "Transição claro/escuro"
        in 55..62 -> "Água correndo"
        in 76..83 -> "Rastro " + listOf("7 cores","vermelho","verde","azul","amarelo","ciano","roxo","branco")[id - 76]
        in 84..93 -> "Correndo " + listOf("vermelho","verde","azul","amarelo","ciano","roxo","branco","7 cores","azul-verde-vermelho","roxo-ciano-amarelo")[id - 84]
        else -> "sem efeito conhecido"
    }

    private fun buildScheduleCard(parent: LinearLayout, turnOn: Boolean) {
        val state = if (turnOn) scheduleOn else scheduleOff
        parent.addView(sectionTitle(if (turnOn) "Ligar automaticamente" else "Desligar automaticamente"))
        val switch = Switch(this).apply {
            text = if (turnOn) "Agendamento de ligar" else "Agendamento de desligar"
            textSize = 17f
            setOnCheckedChangeListener { _, checked ->
                if (!updatingScheduleUi) {
                    state.enabled = checked
                    saveScheduleState()
                }
            }
        }
        if (turnOn) scheduleOnSwitch = switch else scheduleOffSwitch = switch
        parent.addView(switch, matchWrap(bottom = 4))

        val timeButton = Button(this).apply {
            textSize = 22f
            setOnClickListener {
                TimePickerDialog(
                    this@MainActivity,
                    { _, hour, minute ->
                        state.hour = hour
                        state.minute = minute
                        saveScheduleState()
                        updateScheduleUi()
                    },
                    state.hour,
                    state.minute,
                    true
                ).show()
            }
        }
        if (turnOn) scheduleOnTimeButton = timeButton else scheduleOffTimeButton = timeButton
        parent.addView(timeButton, matchWrap(bottom = 4))

        val dayLabels = listOf("Seg", "Ter", "Qua", "Qui", "Sex", "Sáb", "Dom")
        val dayRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val buttons = if (turnOn) scheduleOnDayButtons else scheduleOffDayButtons
        dayLabels.forEachIndexed { index, label ->
            val button = Button(this).apply {
                text = label
                textSize = 13f
                setPadding(dp(2), dp(6), dp(2), dp(6))
                setOnClickListener {
                    state.dayMask = state.dayMask xor (1 shl index)
                    saveScheduleState()
                    updateScheduleUi()
                }
            }
            buttons.add(button)
            dayRow.addView(button, weighted())
        }
        parent.addView(dayRow, matchWrap(bottom = 10))
    }

    private fun updateScheduleUi() {
        if (!::scheduleOnSwitch.isInitialized) return
        updatingScheduleUi = true
        scheduleOnSwitch.isChecked = scheduleOn.enabled
        scheduleOffSwitch.isChecked = scheduleOff.enabled
        scheduleOnTimeButton.text = formatTime(scheduleOn)
        scheduleOffTimeButton.text = formatTime(scheduleOff)
        updateDayButtons(scheduleOnDayButtons, scheduleOn.dayMask)
        updateDayButtons(scheduleOffDayButtons, scheduleOff.dayMask)
        updatingScheduleUi = false
    }

    private fun updateDayButtons(buttons: List<Button>, mask: Int) {
        buttons.forEachIndexed { index, button ->
            val selected = mask and (1 shl index) != 0
            button.setBackgroundColor(
                if (selected) Color.rgb(46, 125, 50) else Color.rgb(224, 224, 224)
            )
            button.setTextColor(if (selected) Color.WHITE else Color.rgb(66, 66, 66))
        }
    }

    private fun formatTime(state: ScheduleState): String =
        "%02d:%02d".format(Locale.US, state.hour, state.minute)

    private fun loadScheduleState() {
        val prefs = getSharedPreferences("ledtestes", Context.MODE_PRIVATE)
        scheduleOn.enabled = prefs.getBoolean("scheduleOnEnabled", false)
        scheduleOn.hour = prefs.getInt("scheduleOnHour", 0)
        scheduleOn.minute = prefs.getInt("scheduleOnMinute", 0)
        scheduleOn.dayMask = prefs.getInt("scheduleOnDays", 0)
        scheduleOff.enabled = prefs.getBoolean("scheduleOffEnabled", false)
        scheduleOff.hour = prefs.getInt("scheduleOffHour", 0)
        scheduleOff.minute = prefs.getInt("scheduleOffMinute", 0)
        scheduleOff.dayMask = prefs.getInt("scheduleOffDays", 0)
    }

    private fun saveScheduleState() {
        getSharedPreferences("ledtestes", Context.MODE_PRIVATE).edit()
            .putBoolean("scheduleOnEnabled", scheduleOn.enabled)
            .putInt("scheduleOnHour", scheduleOn.hour)
            .putInt("scheduleOnMinute", scheduleOn.minute)
            .putInt("scheduleOnDays", scheduleOn.dayMask)
            .putBoolean("scheduleOffEnabled", scheduleOff.enabled)
            .putInt("scheduleOffHour", scheduleOff.hour)
            .putInt("scheduleOffMinute", scheduleOff.minute)
            .putInt("scheduleOffDays", scheduleOff.dayMask)
            .apply()
    }

    private fun saveSchedulesToStrip() {
        saveScheduleState()
        if ((scheduleOn.enabled && scheduleOn.dayMask == 0) ||
            (scheduleOff.enabled && scheduleOff.dayMask == 0)
        ) {
            Toast.makeText(
                this,
                "Escolha pelo menos um dia da semana",
                Toast.LENGTH_LONG
            ).show()
            log("Agendamento não enviado: falta escolher o dia da semana.")
            return
        }
        if (gatt == null || writeCharacteristic == null) {
            Toast.makeText(this, "Conecte na fita primeiro", Toast.LENGTH_LONG).show()
            log("Agendamento guardado no celular; conecte na fita e salve de novo para enviar.")
            return
        }
        // Salva na hora, acertando o relógio com o horário completo do celular.
        // Como este controlador guarda a "fase" dos segundos do ajuste, o app
        // faz sozinho um ajuste fino no virar do próximo minuto (segundos
        // zerados), sem travar a tela nem exigir espera do usuário.
        sendClockSync(exactSeconds = true)
        sendSchedule(true, scheduleOn)
        sendSchedule(false, scheduleOff)
        val now = Calendar.getInstance()
        val waitMs = (60 - now.get(Calendar.SECOND)) * 1000L -
            now.get(Calendar.MILLISECOND) + 150L
        if (now.get(Calendar.SECOND) == 0) {
            showScheduleStatus(
                "✓ Agendamento salvo na fita, com os segundos zerados. " +
                    "Ele vai disparar no começo exato do minuto escolhido.",
                done = true
            )
            handler.postDelayed({ querySchedules() }, 700)
        } else {
            log("Agendamento salvo; ajuste fino automático em ${(waitMs / 1000).toInt()}s.")
            setStatus("Agendamento salvo. Ajuste fino automático no virar do minuto…")
            startScheduleCountdown(waitMs)
            handler.postDelayed({ sendSchedulesNow() }, waitMs)
        }
    }

    private fun showScheduleStatus(text: String, done: Boolean) {
        if (!::scheduleStatusView.isInitialized) return
        scheduleStatusView.text = text
        if (done) {
            scheduleStatusView.setBackgroundColor(Color.rgb(200, 230, 201))
            scheduleProgress.visibility = android.view.View.GONE
            scheduleCountdown?.let { handler.removeCallbacks(it) }
            scheduleCountdown = null
        } else {
            scheduleStatusView.setBackgroundColor(Color.rgb(255, 243, 224))
            scheduleStatusView.setTextColor(Color.rgb(230, 81, 0))
            scheduleProgress.visibility = android.view.View.VISIBLE
        }
        if (done) scheduleStatusView.setTextColor(Color.rgb(27, 94, 32))
    }

    private fun startScheduleCountdown(waitMs: Long) {
        scheduleCountdown?.let { handler.removeCallbacks(it) }
        val deadline = System.currentTimeMillis() + waitMs
        val runnable = object : Runnable {
            override fun run() {
                val remainingMs = deadline - System.currentTimeMillis()
                if (remainingMs <= 0) {
                    showScheduleStatus("Fazendo o ajuste fino dos segundos…", done = false)
                    return
                }
                val seconds = ((remainingMs + 999) / 1000).toInt()
                showScheduleStatus(
                    "✓ Agendamento já salvo na fita.\n" +
                        "⏳ Ajuste fino dos segundos em $seconds segundo(s), " +
                        "no virar do minuto. Se puder, mantenha o celular conectado até lá.",
                    done = false
                )
                handler.postDelayed(this, 250)
            }
        }
        scheduleCountdown = runnable
        handler.post(runnable)
    }

    private fun sendSchedulesNow() {
        if (gatt == null || writeCharacteristic == null) {
            log("Agendamento não enviado: a fita desconectou durante a espera.")
            setStatus("Desconectado. Conecte na fita e salve o agendamento de novo.")
            showScheduleStatus(
                "✗ A fita desconectou durante a espera. Conecte de novo e salve outra vez.",
                done = true
            )
            return
        }
        sendClockSync()
        sendSchedule(true, scheduleOn)
        sendSchedule(false, scheduleOff)
        handler.postDelayed({ querySchedules() }, 700)
        setStatus("Agendamento salvo na fita, com os segundos zerados.")
        showScheduleStatus(
            "✓ Agendamento salvo na fita, com os segundos zerados. " +
                "Ele vai disparar no começo exato do minuto escolhido.",
            done = true
        )
    }

    private fun sendClockSync(exactSeconds: Boolean = false) {
        val now = Calendar.getInstance()
        val year = now.get(Calendar.YEAR)
        val weekday = ((now.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1 // 1=segunda … 7=domingo
        val bytes = byteArrayOf(
            0xBC.toByte(), 0x0B, 0x07,
            hi(year), lo(year),
            (now.get(Calendar.MONTH) + 1).toByte(),
            now.get(Calendar.DAY_OF_MONTH).toByte(),
            now.get(Calendar.HOUR_OF_DAY).toByte(),
            now.get(Calendar.MINUTE).toByte(),
            if (exactSeconds) now.get(Calendar.SECOND).toByte() else 0x00,
            0x55,
            weekday.toByte()
        )
        sendFrame(bytes, "Acertar relógio da fita")
    }

    private fun sendSchedule(turnOn: Boolean, state: ScheduleState) {
        val mask = (state.dayMask and 0x7F) or if (state.enabled) 0 else 0x80
        val bytes = frame(
            0x0D,
            byteArrayOf(
                0x01,
                if (turnOn) 0x01 else 0x00,
                if (state.enabled) 0x01 else 0x00,
                mask.toByte(),
                state.hour.toByte(),
                state.minute.toByte()
            )
        )
        sendFrame(
            bytes,
            "Agendamento ${if (turnOn) "ligar" else "desligar"} " +
                "${formatTime(state)} ${if (state.enabled) "ativado" else "desativado"}"
        )
    }

    private fun querySchedules() {
        if (gatt == null || writeCharacteristic == null) return
        sendFrame(frame(0x0C, byteArrayOf(0x01)), "Consultar agendamentos")
    }

    private fun handleScheduleReply(value: ByteArray) {
        if (value.size < 9 || (value[1].toInt() and 0xFF) != 0x0D) return
        val turnOn = (value[4].toInt() and 0xFF) == 1
        val state = if (turnOn) scheduleOn else scheduleOff
        state.enabled = (value[5].toInt() and 0xFF) != 0
        state.dayMask = value[6].toInt() and 0x7F
        state.hour = value[7].toInt() and 0xFF
        state.minute = value[8].toInt() and 0xFF
        saveScheduleState()
        updateScheduleUi()
        log(
            "Agendamento lido da fita: ${if (turnOn) "ligar" else "desligar"} " +
                "${formatTime(state)}, ${if (state.enabled) "ativado" else "desativado"}."
        )
    }

    private fun sendMicMode(on: Boolean) {
        sendFrame(
            frame(0x0F, byteArrayOf(if (on) 0x01 else 0x00)),
            if (on) "Ligar microfone" else "Desligar microfone"
        )
    }

    private fun sendMicSensitivity(percent: Int) {
        sendFrame(
            frame(0x12, byteArrayOf(percent.coerceIn(0, 100).toByte())),
            "Sensibilidade do microfone $percent"
        )
    }

    private var sequenceRunning = false

    private fun runSequenceExperiment() {
        if (sequenceRunning) {
            log("A sequência experimental já está rodando.")
            return
        }
        sequenceRunning = true
        log("Sequência experimental: ligando microfone e variando a sensibilidade…")
        sendMicMode(true)
        val steps = (0..100 step 4) + (96 downTo 0 step 4)
        steps.forEachIndexed { index, value ->
            handler.postDelayed({
                sendMicSensitivity(value)
                if (index == steps.lastIndex) {
                    sequenceRunning = false
                    log("Sequência experimental terminada.")
                }
            }, 600L + index * 140L)
        }
    }

    private fun sendPower(on: Boolean) {
        sendFrame(byteArrayOf(0xBC.toByte(), 0x01, 0x01, if (on) 0x01 else 0x00, 0x55), if (on) "Ligar" else "Desligar")
    }

    private fun sendColor(hue: Int, saturation: Int) {
        sendFrame(
            frame(
                0x04,
                byteArrayOf(
                    hi(hue), lo(hue), hi(saturation), lo(saturation), 0x00, 0x00
                )
            ),
            "Cor matiz=$hue saturação=$saturation"
        )
    }

    private fun sendBrightness(percent: Int) {
        val value = (percent.coerceIn(0, 100) * 1024 / 100).coerceAtLeast(10)
        sendFrame(
            frame(0x05, byteArrayOf(hi(value), lo(value), 0, 0, 0, 0)),
            "Brilho $percent%"
        )
    }

    private fun sendEffect(effectId: Int) {
        sendFrame(frame(0x06, byteArrayOf(hi(effectId), lo(effectId))), "Efeito 0x${effectId.toString(16).uppercase(Locale.US)}")
    }

    private fun sendReverse(reverse: Boolean) {
        // Na integração conhecida: 1 = direção normal, 0 = invertida.
        sendFrame(frame(0x07, byteArrayOf(if (reverse) 0x00 else 0x01)), "Direção ${if (reverse) "invertida" else "normal"}")
    }

    private fun sendSpeed(percent: Int) {
        sendFrame(frame(0x08, byteArrayOf(percent.coerceIn(0, 100).toByte())), "Velocidade $percent")
    }

    private fun sendLedCount(count: Int) {
        sendFrame(frame(0x03, byteArrayOf(hi(count), lo(count))), "Quantidade de LEDs: $count")
    }

    private fun frame(opcode: Int, args: ByteArray): ByteArray {
        return byteArrayOf(0xBC.toByte(), opcode.toByte(), args.size.toByte()) + args + byteArrayOf(0x55)
    }

    private fun sendFrame(bytes: ByteArray, label: String) {
        if (gatt == null || writeCharacteristic == null) {
            Toast.makeText(this, "Conecte na fita primeiro", Toast.LENGTH_SHORT).show()
            log("Comando não enviado ($label): sem conexão pronta.")
            return
        }
        log("$label → ${bytes.toHex()}")
        writeQueue.add(bytes)
        drainWriteQueue()
    }

    private fun drainWriteQueue() {
        if (writing) return
        val currentGatt = gatt ?: return
        val characteristic = writeCharacteristic ?: return
        val next = writeQueue.poll() ?: return
        writing = true
        try {
            characteristic.writeType =
                if (characteristic.properties and
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                ) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            @Suppress("DEPRECATION")
            characteristic.value = next
            @Suppress("DEPRECATION")
            val accepted = currentGatt.writeCharacteristic(characteristic)
            if (!accepted) {
                log("O Android não aceitou a escrita; tentando de novo…")
                writing = false
                writeQueue.addFirst(next)
                handler.postDelayed({ drainWriteQueue() }, 250)
            } else if (characteristic.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                // Sem resposta, libera a fila depois de uma pequena pausa.
                handler.postDelayed({
                    writing = false
                    drainWriteQueue()
                }, 90)
            }
        } catch (e: SecurityException) {
            writing = false
            log("Permissão negada ao enviar comando: ${e.message}")
            ensurePermissions()
        }
    }

    private fun ensurePermissions(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), 1001)
        setStatus("Permita o acesso ao Bluetooth para procurar a fita.")
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                setStatus("Permissão concedida. Toque em “Procurar fita”.")
            } else {
                setStatus("Permissão negada. Sem ela, o app não encontra a fita.")
            }
        }
    }

    private fun isLocationEnabled(): Boolean {
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            false
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? {
        return try {
            device.name
        } catch (_: SecurityException) {
            null
        }
    }

    private fun scoreDevice(name: String, services: List<UUID>): Int {
        var score = 0
        val upper = name.uppercase(Locale.US)
        if (upper.contains("GATT")) score += 50
        if (upper.contains("MRSTAR") || upper.contains("MR STAR")) score += 50
        if (upper.contains("DEMO")) score += 30
        if (upper.contains("LED")) score += 10
        if (services.any { it == UUID_2022 }) score += 40
        if (services.any { it == UUID_FFF0 }) score += 40
        return score
    }

    private fun shareLog() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Registro do LED Lamp")
            putExtra(Intent.EXTRA_TEXT, "Favoritos: " + favoriteEffects.joinToString(", ") + "\n\n" + logView.text.toString())
        }
        startActivity(Intent.createChooser(intent, "Compartilhar registro"))
    }

    private fun setStatus(text: String) {
        runOnUiThread { statusView.text = text }
    }

    private fun log(message: String) {
        runOnUiThread {
            if (::logView.isInitialized) {
                val current = logView.text.toString()
                logView.text = if (current.isEmpty()) message else "$current\n$message"
            }
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 19f
        setTextColor(Color.rgb(27, 94, 32))
        setPadding(0, dp(10), 0, dp(6))
    }

    private fun sliderLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setPadding(0, dp(8), 0, 0)
    }

    private fun matchWrap(bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(bottom) }

    private fun weighted(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
            marginStart = dp(4)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hi(value: Int): Byte = ((value shr 8) and 0xFF).toByte()
    private fun lo(value: Int): Byte = (value and 0xFF).toByte()

    private fun shortUuid(uuid: UUID): String {
        val text = uuid.toString().uppercase(Locale.US)
        return if (text.startsWith("0000") && text.endsWith("-0000-1000-8000-00805F9B34FB")) {
            "0x" + text.substring(4, 8)
        } else {
            text
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString(" ") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

    companion object {
        private val UUID_2022: UUID = UUID.fromString("00002022-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF0: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF3: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF4: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

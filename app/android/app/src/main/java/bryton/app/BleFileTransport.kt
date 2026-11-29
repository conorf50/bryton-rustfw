// The file service over Android's GATT client on the bonded unit (src/link/filesvc.rs): service aa3c0001,
// Control aa3c0002 (write with response), Data aa3c0003 (notify). The Android twin of the iOS BleFileTransport.swift.
// Android runs one GATT operation at a time and drops any started before the last one's callback: see `ops`.

package bryton.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.UUID

/** Where the commands go and the notifications come from. */
interface FileTransport {
    var onData: ((ByteArray) -> Unit)?
    /** Control and Data are usable (again, after a drop). */
    var onReady: (() -> Unit)?
    /** The link dropped; the transport reconnects by itself and calls onReady. */
    var onLost: (() -> Unit)?
    /** A Control write was taken by the unit: the next one may go. */
    var onWriteDone: (() -> Unit)?
    /** A failure the user should read. */
    var onError: ((String) -> Unit)?
    /** The debug line (negotiated write length). */
    var onDebug: ((String) -> Unit)?
    fun start()
    /** The most bytes one Control write may carry. */
    val writeLength: Int
    fun write(bytes: ByteArray)
    fun close()
}

// MainActivity creates this only once BLUETOOTH_SCAN and BLUETOOTH_CONNECT are granted.
@SuppressLint("MissingPermission")
class BleFileTransport(private val context: Context) : FileTransport {
    override var onData: ((ByteArray) -> Unit)? = null
    override var onReady: (() -> Unit)? = null
    override var onLost: (() -> Unit)? = null
    override var onWriteDone: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onDebug: ((String) -> Unit)? = null

    // GATT callbacks and all the state below run on this thread; the callbacks above are called on main, in order.
    private val thread = HandlerThread("ble-file").apply { start() }
    private val ble = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var subscribeTries = 0
    private var scanning = false
    @Volatile private var mtu = DEFAULT_MTU

    // Each op starts one GATT call and returns whether the stack took it; its callback calls next().
    private val ops = ArrayDeque<() -> Boolean>()
    private var opInFlight = false
    private var mtuPending = false

    private fun onMain(f: () -> Unit) { main.post(f) }

    private fun fail(m: String) = onMain { onError?.invoke(m) }

    override fun start() { ble.post { find() } }

    /** The unit has no long-write memory: a Control write must fit one ATT packet, MTU - 3 bytes. */
    override val writeLength: Int get() = mtu - 3

    override fun write(bytes: ByteArray) {
        ble.post {
            val g = gatt ?: return@post
            val c = control ?: return@post
            enqueue { g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS }
        }
    }

    override fun close() {
        ble.post {
            stopScan()
            gatt?.close()
            gatt = null
            thread.quitSafely()
        }
    }

    /** A bonded or already connected S510 first (it does not advertise while the phone holds the link), else a scan. */
    private fun find() {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null) return fail("This phone has no Bluetooth.")
        if (!adapter.isEnabled) return fail("Bluetooth is off. Turn it on, then reopen the app.")
        val known = manager.getConnectedDevices(BluetoothProfile.GATT) + adapter.bondedDevices
        val unit = known.firstOrNull { it.name?.startsWith(UNIT_NAME) == true }
        if (unit != null) {
            connect(unit, autoConnect = false)
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return fail("Bluetooth is off. Turn it on, then reopen the app.")
        // No service filter: that the advertisement carries 0x180F is inferred (docs/app.md), the name is certain.
        scanning = true
        scanner.startScan(scan)
        onMain { onDebug?.invoke("No bonded $UNIT_NAME: scanning (on the unit, open PHONE > PAIR)") }
    }

    private val scan = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
            if (!name.startsWith(UNIT_NAME)) return
            ble.post {
                if (gatt != null) return@post
                stopScan()
                connect(result.device, autoConnect = false)
            }
        }

        override fun onScanFailed(errorCode: Int) = fail("Could not search for the unit (error $errorCode).")
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(scan)
    }

    // Its replacement (BluetoothGattConnectionSettings) exists only from API 37; this one works from minSdk 33 up.
    @Suppress("DEPRECATION")
    private fun connect(device: BluetoothDevice, autoConnect: Boolean) {
        gatt = device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, ble)
    }

    private fun enqueue(op: () -> Boolean) {
        ops.addLast(op)
        if (!opInFlight) runNext()
    }

    private fun runNext() {
        while (ops.isNotEmpty()) {
            if (ops.removeFirst()()) {
                opInFlight = true
                ble.postDelayed(stuck, OP_TIMEOUT_MS)
                return
            }
        }
        opInFlight = false
    }

    private fun next() {
        ble.removeCallbacks(stuck)
        opInFlight = false
        runNext()
    }

    // A call never answered: the MTU request (seen on a link HID kept up while the app restarted) goes on at 23;
    // anything else drops the link.
    private val stuck = Runnable {
        if (mtuPending) {
            mtuPending = false
            next()
        } else {
            gatt?.let { drop(it, "a Bluetooth call got no answer") }
        }
    }

    /** Forgets the link and connects again with a fresh client: reusing one after an error (often 133) keeps failing. */
    private fun drop(g: BluetoothGatt, why: String) {
        ble.removeCallbacks(stuck)
        control = null
        dataChar = null
        ops.clear()
        opInFlight = false
        mtuPending = false
        onMain {
            onDebug?.invoke("Link dropped ($why), reconnecting")
            onLost?.invoke()
        }
        g.close()
        if (gatt === g) gatt = null
        ble.postDelayed({ if (gatt == null) connect(g.device, autoConnect = true) }, 1000)
    }

    private fun subscribe(g: BluetoothGatt, d: BluetoothGattCharacteristic) = enqueue {
        val cccd = d.getDescriptor(CCCD)
        cccd != null && g.setCharacteristicNotification(d, true) &&
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mtu = DEFAULT_MTU
                enqueue {
                    mtuPending = g.requestMtu(UNIT_MTU)
                    mtuPending
                }
                enqueue { g.discoverServices() }
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) drop(g, "status $status")
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            mtuPending = false
            if (status == BluetoothGatt.GATT_SUCCESS) this@BleFileTransport.mtu = mtu
            next()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            next()
            val s = g.getService(SERVICE)
            val c = s?.getCharacteristic(CONTROL)
            val d = s?.getCharacteristic(DATA)
            if (c == null || d == null) return fail(STALE_TABLE)
            control = c
            dataChar = d
            subscribeTries = 0
            subscribe(g, d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            next()
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val m = "Write length ${mtu - 3} B (MTU $mtu)"
                onMain {
                    onDebug?.invoke(m)
                    onReady?.invoke()
                }
            } else if (needsEncryption(status) && subscribeTries < 3) {
                // the first use of a bonded characteristic can fail while the link encrypts: try again shortly
                subscribeTries += 1
                ble.postDelayed({ if (gatt === g) dataChar?.let { subscribe(g, it) } }, 1000)
            } else {
                fail("Could not subscribe (status $status).")
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == DATA) onMain { onData?.invoke(value) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            next()
            when {
                status == BluetoothGatt.GATT_SUCCESS -> onMain { onWriteDone?.invoke() }
                // not ready: the silence timer sends the command again, once encrypted
                needsEncryption(status) -> {
                    onMain { onLost?.invoke() }
                    main.postDelayed({ onReady?.invoke() }, 1000)
                }
                else -> fail("Write failed (status $status).")
            }
        }
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("aa3c0001-98d8-4772-99ed-dfb117c6746f")
        val CONTROL: UUID = UUID.fromString("aa3c0002-98d8-4772-99ed-dfb117c6746f")
        val DATA: UUID = UUID.fromString("aa3c0003-98d8-4772-99ed-dfb117c6746f")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val UNIT_NAME = "S510"
        const val DEFAULT_MTU = 23
        // The unit's radio is configured for ATT MTU 247 (docs/app.md, the fast link).
        const val UNIT_MTU = 247
        // Longer than any answer seen (MTU and discovery about 0.1 s, a write's response one connection event).
        const val OP_TIMEOUT_MS = 5000L
        // A missing service means Android holds an old copy of the unit's table (no Service Changed: docs/app.md).
        const val STALE_TABLE =
            "The phone has an old copy of the unit's services. In Settings > Connected devices, forget S510, then on the unit open PHONE > PAIR and pair again."

        fun needsEncryption(status: Int) =
            status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION || status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
    }
}

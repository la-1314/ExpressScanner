package com.express.scanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.express.scanner.adapter.WaybillAdapter
import com.express.scanner.databinding.ActivityMainBinding
import com.express.scanner.model.Waybill
import com.express.scanner.util.WaybillExtractor
import com.express.scanner.util.WaybillPersistence
import com.express.scanner.util.WaybillStore

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = WaybillAdapter()

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 扫描结束后刷新列表并保存状态
        refreshList()
        saveState()
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCameraActivity()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvList.adapter = adapter

        binding.btnExtract.setOnClickListener { extract() }
        binding.btnClear.setOnClickListener { clearAll() }
        binding.btnScan.setOnClickListener { checkCameraAndStart() }

        // 恢复上次未完成的运单列表
        val restored = WaybillPersistence.load(this)
        if (restored != null) {
            WaybillStore.setAll(restored)
        }
        refreshList()
    }

    override fun onPause() {
        super.onPause()
        // 退出/切后台时保存（未全部扫完才保留）
        saveState()
    }

    private fun extract() {
        val text = binding.etInput.text.toString()
        val waybills: List<Waybill> = WaybillExtractor.extract(text)
        WaybillStore.setAll(waybills)
        refreshList()
        saveState()
        if (waybills.isEmpty()) {
            toast(R.string.empty_result)
        } else {
            toast(getString(R.string.result_count, waybills.size))
        }
    }

    /** 清空：列表 + 持久化数据 */
    private fun clearAll() {
        binding.etInput.setText("")
        WaybillStore.clear()
        WaybillPersistence.clear(this)
        refreshList()
    }

    /** 保存状态：全部已扫完 → 不保存（下次进入自动清空） */
    private fun saveState() {
        if (WaybillStore.allScanned()) {
            // 全部扫完，退出后自动清空
            WaybillPersistence.clear(this)
        } else {
            WaybillPersistence.save(this, WaybillStore.list)
        }
    }

    private fun refreshList() {
        val list = WaybillStore.list
        // 必须提交副本：DiffUtil 对同一个对象引用判定「内容未变」，不会重新绑定
        adapter.submitList(list.map { it.copy() })
        binding.tvCount.text = getString(R.string.result_count, list.size)
        binding.tvScannedCount.text = "已扫描 ${list.count { it.scanned }}/${list.size}"
        binding.tvEmpty.visibility =
            if (list.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun checkCameraAndStart() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startCameraActivity()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCameraActivity() {
        cameraLauncher.launch(Intent(this, CameraActivity::class.java))
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    private fun toast(resId: Int) =
        android.widget.Toast.makeText(this, resId, android.widget.Toast.LENGTH_SHORT).show()
}

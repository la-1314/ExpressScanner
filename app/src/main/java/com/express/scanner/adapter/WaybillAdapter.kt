package com.express.scanner.adapter

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.express.scanner.R
import com.express.scanner.databinding.ItemWaybillBinding
import com.express.scanner.model.Waybill
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WaybillAdapter :
    ListAdapter<Waybill, WaybillAdapter.WaybillVH>(DIFF) {

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Waybill>() {
            override fun areItemsTheSame(old: Waybill, new: Waybill) = old.number == new.number
            override fun areContentsTheSame(old: Waybill, new: Waybill) = old == new
        }
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    /** RecyclerView 引用，用于回车时滚动到下一个 */
    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(rv: RecyclerView) {
        super.onAttachedToRecyclerView(rv)
        recyclerView = rv
    }

    override fun onDetachedFromRecyclerView(rv: RecyclerView) {
        super.onDetachedFromRecyclerView(rv)
        recyclerView = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WaybillVH {
        val binding = ItemWaybillBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return WaybillVH(binding)
    }

    override fun onBindViewHolder(holder: WaybillVH, position: Int) {
        holder.bind(getItem(position), position)
    }

    inner class WaybillVH(private val binding: ItemWaybillBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: Waybill, position: Int) = with(binding) {
            tvNumber.text = item.number
            if (item.carrier.isNullOrEmpty()) {
                tvCarrier.visibility = android.view.View.GONE
            } else {
                tvCarrier.text = item.carrier
                tvCarrier.visibility = android.view.View.VISIBLE
            }
            if (item.scanned) {
                dotStatus.setBackgroundResource(R.drawable.bg_dot_green)
                val time = if (item.scanTime > 0) timeFmt.format(Date(item.scanTime)) else ""
                tvStatus.text = "已扫描 · $time"
            } else {
                dotStatus.setBackgroundResource(R.drawable.bg_dot_gray)
                tvStatus.text = "待扫描"
            }

            // 取件码：先移除旧监听器避免回收复用触发
            etPickupCode.setOnEditorActionListener(null)
            etPickupCode.setText(item.pickupCode ?: "")

            // 回车（IME actionNext）：保存并跳到下一个输入框
            etPickupCode.setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_NEXT) {
                    savePickupCode(item, v.text.toString())
                    hideKeyboard(v)
                    focusNext(position)
                    true
                } else false
            }

            // 失焦时也保存
            etPickupCode.setOnFocusChangeListener { v, hasFocus ->
                if (!hasFocus) {
                    savePickupCode(item, (v as android.widget.EditText).text.toString())
                }
            }

            btnCopy.setOnClickListener {
                val cm = it.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("waybill", item.number))
                Toast.makeText(it.context, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            }
        }

        private fun savePickupCode(item: Waybill, code: String) {
            val trimmed = code.trim().ifEmpty { null }
            item.pickupCode = trimmed
            com.express.scanner.util.WaybillStore.updatePickupCode(item.number, trimmed)
        }

        private fun focusNext(currentPosition: Int) {
            val rv = recyclerView ?: return
            val next = currentPosition + 1
            if (next >= itemCount) {
                // 最后一个，收起键盘
                return
            }
            // 滚动到下一个并聚焦其输入框
            rv.post {
                val nextVh = rv.findViewHolderForAdapterPosition(next)
                if (nextVh != null) {
                    (nextVh as WaybillVH).binding.etPickupCode.requestFocus()
                } else {
                    // 先滚动到可见，再等布局完成后聚焦
                    rv.smoothScrollToPosition(next)
                    rv.postDelayed({
                        val vh = rv.findViewHolderForAdapterPosition(next)
                        (vh as? WaybillVH)?.binding?.etPickupCode?.requestFocus()
                    }, 300)
                }
            }
        }

        private fun hideKeyboard(v: android.view.View) {
            val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
        }
    }
}

package com.example

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import com.example.databinding.DialogApiComposerBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Interactive API Request Composer and Replay tool.
 * Enables developers to modify HTTP method, URL, headers, and payload, re-send live requests,
 * and view server response status, headers, and body.
 */
class ApiComposerBottomSheet : BottomSheetDialogFragment() {

    private var _binding: DialogApiComposerBinding? = null
    private val binding get() = _binding!!

    private var initialLog: ApiRequestLog? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var lastResponseBody: String = ""

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let {
                val behavior = BottomSheetBehavior.from(it)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
            }
        }
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogApiComposerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val methods = arrayOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, methods)
        binding.spinnerComposerMethod.adapter = adapter

        // Prepopulate if opened from an existing request
        initialLog?.let { log ->
            val cleanMethod = if (log.method == "CONNECT" || log.isDnsEvent) "GET" else log.method.uppercase()
            val methodIdx = methods.indexOf(cleanMethod).coerceAtLeast(0)
            binding.spinnerComposerMethod.setSelection(methodIdx)

            binding.etComposerUrl.setText(log.url)

            val headersText = buildString {
                for ((k, v) in log.requestHeaders) {
                    if (k.equals("Proxy-Connection", true) || k.equals("Host", true)) continue
                    append("$k: $v\n")
                }
            }
            binding.etComposerHeaders.setText(headersText.trim())

            binding.etComposerBody.setText(log.requestBody)
        } ?: run {
            binding.etComposerUrl.setText("https://httpbin.org/get")
            binding.etComposerHeaders.setText("Accept: application/json\nUser-Agent: APKExtractor-Composer/2.0")
        }

        binding.btnComposerClose.setOnClickListener {
            dismiss()
        }

        binding.btnComposerSend.setOnClickListener {
            executeRequest()
        }

        binding.btnComposerCopyResponse.setOnClickListener {
            if (lastResponseBody.isNotEmpty()) {
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("API Response", lastResponseBody))
                Toast.makeText(requireContext(), "Copied response to clipboard", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun executeRequest() {
        val selectedMethod = binding.spinnerComposerMethod.selectedItem.toString()
        val rawUrl = binding.etComposerUrl.text?.toString()?.trim().orEmpty()

        if (rawUrl.isBlank()) {
            binding.etComposerUrl.error = "URL cannot be empty"
            return
        }

        val finalUrl = if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
            "https://$rawUrl"
        } else {
            rawUrl
        }

        val rawHeaders = binding.etComposerHeaders.text?.toString().orEmpty()
        val rawBody = binding.etComposerBody.text?.toString().orEmpty()

        binding.pbComposerLoading.visibility = View.VISIBLE
        binding.btnComposerSend.isEnabled = false
        binding.tvComposerStatusBadge.text = getString(R.string.api_composer_sending)
        binding.tvComposerResponseHeader.visibility = View.GONE
        binding.tvComposerResponseBody.visibility = View.GONE
        binding.btnComposerCopyResponse.visibility = View.GONE

        scope.launch {
            val startNs = System.nanoTime()
            val result = withContext(Dispatchers.IO) {
                try {
                    val headerBuilder = Headers.Builder()
                    for (line in rawHeaders.lines()) {
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim()
                            val value = line.substring(colon + 1).trim()
                            if (name.isNotEmpty()) {
                                try {
                                    headerBuilder.add(name, value)
                                } catch (_: Exception) {}
                            }
                        }
                    }

                    val mediaType = headerBuilder.build()["Content-Type"]?.toMediaTypeOrNull()
                        ?: "application/json; charset=utf-8".toMediaTypeOrNull()

                    val requestBody = when (selectedMethod) {
                        "POST", "PUT", "PATCH" -> rawBody.toRequestBody(mediaType)
                        "DELETE" -> if (rawBody.isNotEmpty()) rawBody.toRequestBody(mediaType) else null
                        else -> null
                    }

                    val req = Request.Builder()
                        .url(finalUrl)
                        .method(selectedMethod, requestBody)
                        .headers(headerBuilder.build())
                        .build()

                    val resp = okHttpClient.newCall(req).execute()
                    val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                    val code = resp.code
                    val message = resp.message
                    val respHeaders = resp.headers
                    val bodyString = resp.body?.string().orEmpty()

                    // Also log to ApiTrafficStore
                    val logId = ApiTrafficStore.nextId()
                    val reqHeadersMap = LinkedHashMap<String, String>()
                    for (i in 0 until req.headers.size) {
                        reqHeadersMap[req.headers.name(i)] = req.headers.value(i)
                    }
                    val respHeadersMap = LinkedHashMap<String, String>()
                    for (i in 0 until respHeaders.size) {
                        respHeadersMap[respHeaders.name(i)] = respHeaders.value(i)
                    }

                    ApiTrafficStore.addLog(
                        ApiRequestLog(
                            id = logId,
                            method = selectedMethod,
                            url = finalUrl,
                            host = req.url.host,
                            port = req.url.port,
                            requestHeaders = reqHeadersMap,
                            requestBody = rawBody,
                            statusCode = code,
                            statusLine = "$code $message",
                            responseHeaders = respHeadersMap,
                            responseBody = bodyString,
                            durationMs = durationMs,
                            bytesTransferred = (rawBody.length + bodyString.length).toLong(),
                            targetPackage = "API Composer"
                        )
                    )

                    ComposerResult.Success(
                        code = code,
                        message = message,
                        durationMs = durationMs,
                        headers = respHeaders,
                        body = bodyString
                    )
                } catch (e: Exception) {
                    val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                    ComposerResult.Failure(e.localizedMessage ?: "Request failed", durationMs)
                }
            }

            if (!isAdded) return@launch

            binding.pbComposerLoading.visibility = View.GONE
            binding.btnComposerSend.isEnabled = true

            when (result) {
                is ComposerResult.Success -> {
                    val statusText = "${result.code} ${result.message} · ${result.durationMs} ms"
                    binding.tvComposerStatusBadge.text = statusText

                    val headersText = buildString {
                        for ((name, value) in result.headers) {
                            append("$name: $value\n")
                        }
                    }
                    binding.tvComposerResponseHeader.text = headersText.trim()
                    binding.tvComposerResponseHeader.visibility = View.VISIBLE

                    val formattedBody = formatJsonIfPossible(result.body)
                    lastResponseBody = formattedBody
                    binding.tvComposerResponseBody.text = formattedBody.ifEmpty { "(Empty response)" }
                    binding.tvComposerResponseBody.visibility = View.VISIBLE
                    binding.btnComposerCopyResponse.visibility = View.VISIBLE
                }
                is ComposerResult.Failure -> {
                    binding.tvComposerStatusBadge.text = "Error · ${result.durationMs} ms"
                    binding.tvComposerResponseHeader.text = result.error
                    binding.tvComposerResponseHeader.visibility = View.VISIBLE
                    binding.tvComposerResponseBody.visibility = View.GONE
                    binding.btnComposerCopyResponse.visibility = View.GONE
                }
            }
        }
    }

    private fun formatJsonIfPossible(text: String): String {
        val trimmed = text.trim()
        return try {
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                JSONObject(trimmed).toString(2)
            } else if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                JSONArray(trimmed).toString(2)
            } else {
                text
            }
        } catch (_: Exception) {
            text
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    sealed class ComposerResult {
        data class Success(
            val code: Int,
            val message: String,
            val durationMs: Long,
            val headers: Headers,
            val body: String
        ) : ComposerResult()

        data class Failure(
            val error: String,
            val durationMs: Long
        ) : ComposerResult()
    }

    companion object {
        const val TAG = "ApiComposerBottomSheet"

        fun newInstance(log: ApiRequestLog? = null): ApiComposerBottomSheet {
            return ApiComposerBottomSheet().apply {
                initialLog = log
            }
        }
    }
}

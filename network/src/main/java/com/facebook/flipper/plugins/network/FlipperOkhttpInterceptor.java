/*
 * Copyright (c) Facebook, Inc. and its affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.facebook.flipper.plugins.network;

import android.text.TextUtils;
import android.util.Pair;

import com.facebook.flipper.core.FlipperArray;
import com.facebook.flipper.core.FlipperConnection;
import com.facebook.flipper.core.FlipperObject;
import com.facebook.flipper.core.FlipperReceiver;
import com.facebook.flipper.core.FlipperResponder;
import com.facebook.flipper.plugins.common.BufferingFlipperPlugin;
import com.facebook.flipper.plugins.network.NetworkReporter.RequestInfo;
import com.facebook.flipper.plugins.network.NetworkReporter.ResponseInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.hss01248.network.body.meta.interceptor.MyAppHelperInterceptor;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

public class FlipperOkhttpInterceptor
    implements Interceptor, BufferingFlipperPlugin.MockResponseConnectionListener {

  // By default, limit body size (request or response) reporting to 1MB to avoid OOM
  private static final long DEFAULT_MAX_BODY_BYTES = 1024 * 1024;

  // 记录已由 NetworkInterceptor 处理过异常的 requestId,供 FlipperExceptionInterceptor 去重
  static final Set<String> reportedExceptionIds = new HashSet<>();
          //ConcurrentHashMap.newKeySet();

  private final long mMaxBodyBytes;

  private final NetworkFlipperPlugin mPlugin;

  private static class PartialRequestInfo extends Pair<String, String> {
    PartialRequestInfo(String url, String method) {
      super(url, method);
    }
  }

  // pair of request url and method
  private Map<PartialRequestInfo, ResponseInfo> mMockResponseMap = new HashMap<>(0);
  private boolean mIsMockResponseSupported;

  public FlipperOkhttpInterceptor(NetworkFlipperPlugin plugin) {
    this(plugin, DEFAULT_MAX_BODY_BYTES, false);
  }

  /** If you want to change the number of bytes displayed for the body, use this constructor */
  public FlipperOkhttpInterceptor(NetworkFlipperPlugin plugin, long maxBodyBytes) {
    this(plugin, maxBodyBytes, false);
  }

  /**
   * To support mock response, addIntercept must be used (instead of addNetworkIntercept) to allow
   * short circuit: https://square.github.io/okhttp/interceptors/ *
   */
  public FlipperOkhttpInterceptor(NetworkFlipperPlugin plugin, boolean isMockResponseSupported) {
    this(plugin, DEFAULT_MAX_BODY_BYTES, isMockResponseSupported);
  }

  public FlipperOkhttpInterceptor(
      NetworkFlipperPlugin plugin, long maxBodyBytes, boolean isMockResponseSupported) {
    mPlugin = plugin;
    mMaxBodyBytes = maxBodyBytes;
    mIsMockResponseSupported = isMockResponseSupported;
    if (isMockResponseSupported) {
      mPlugin.setConnectionListener(this);
    }
  }

  @Override
  public Response intercept(Interceptor.Chain chain) throws IOException {
    final long requestStartMs = System.currentTimeMillis();
    Request request = chain.request();
    okhttp3.Call callObj = null;
    try {
        callObj = chain.call();
    } catch (Throwable ignore) {}
    final okhttp3.Call call = callObj;
    FlipperPerfEventListener.ensureCallTracked(call);
    final Pair<Request, Buffer> requestWithClonedBody = cloneBodyAndInvalidateRequest(request,"");
    request = requestWithClonedBody.first;
    // 优先使用 FlipperExceptionInterceptor 传来的 requestId,保证两个拦截器使用同一 ID
    String exceptionReqId = request.header(FlipperExceptionInterceptor.HEADER_EXCEPTION_REQ_ID);
    final String identifier = (exceptionReqId != null && !exceptionReqId.isEmpty()) ? exceptionReqId : UUID.randomUUID().toString();
    mPlugin.reportRequest(
        convertRequest(
            request.newBuilder().build(), requestWithClonedBody.second, identifier, requestStartMs));

    request = MyAppHelperInterceptor.removeDebugHeaders(request);
    // Check if there is a mock response
    final Response mockResponse = mIsMockResponseSupported ? getMockResponse(request) : null;
    Response response = null;
    try {
        response = mockResponse != null ? mockResponse : chain.proceed(request);
      final long responseReceivedMs = System.currentTimeMillis();

      // 图片: 边接收边完整落盘,不阻塞;完成后向 Flipper 上报缩略图与 EXIF
      if (FlipperImageResponseUtil.shouldHandleAsImageResponse(response)) {
        response =
            FlipperImageResponseUtil.wrapForFlipper(
                response,
                mPlugin,
                identifier,
                mockResponse != null,
                requestStartMs,
                responseReceivedMs,
                (resp, body, rid, mock, t0, t1) ->
                    convertResponseWithBytes(resp, body, rid, mock, t0, t1, call));
        final ResponseInfo responseInfo =
            convertResponseWithBytes(
                response, null, identifier, mockResponse != null, requestStartMs, responseReceivedMs, call);
        responseInfo.headers.add(
            new NetworkReporter.Header("X-Flipper-Image-Stream", "true"));
        mPlugin.reportResponse(responseInfo);
        return response;
      }

      // 检测是否为流式响应(SSE/大文件下载等)
      if (isStreamingResponse(response)) {
        // 对于流式响应,使用包装器,不阻塞
        response =
            wrapStreamingResponse(
                response, identifier, mockResponse != null, requestStartMs, responseReceivedMs, call);
        // 只上报响应头信息,body会在流式传输过程中记录
        final ResponseInfo responseInfo =
            convertResponse(
                response,
                null,
                identifier,
                mockResponse != null,
                requestStartMs,
                responseReceivedMs,
                call);
        responseInfo.headers.add(new NetworkReporter.Header("X-Flipper-Streaming", "true"));
        mPlugin.reportResponse(responseInfo);
        return response; // 立即返回,不阻塞
      } else {
        // 原有逻辑: 普通响应完整读取
        final Buffer responseBody = cloneBodyForResponse(response, mMaxBodyBytes);
        final ResponseInfo responseInfo =
            convertResponse(
                response,
                responseBody,
                identifier,
                mockResponse != null,
                requestStartMs,
                responseReceivedMs,
                call);
        mPlugin.reportResponse(responseInfo);
        return response;
      }
    }catch (Throwable throwable){
      // 标记该 requestId 已处理,防止 FlipperExceptionInterceptor 重复上报
      reportedExceptionIds.add(identifier);
      final String str = getExceptionToString(throwable);
      //Log.e("ex","jjjjj->"+new String(bytes));
      //  clonedBuffer = Okio.buffer(Okio.sink(new ByteArrayOutputStream(bytes.length))).buffer();
      //   clonedBuffer.write(bytes);
     /* Buffer responseBody = Okio.buffer(Okio.sink(new ByteArrayOutputStream(bytes.length))).buffer();
      responseBody.write(bytes);*/
      ResponseBody body = ResponseBody.create( MediaType.parse("text/plain"),str);

      //Sun, 27 Jun 2021 02:59:30 GMT
      SimpleDateFormat sdf = new SimpleDateFormat("EEE dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
      String date = sdf.format(new Date());

      Response response1 = new Response.Builder().header("exception",throwable.getClass().getName())
              .header("msg",throwable.getMessage()+"")
              .header("Date",date)
              .receivedResponseAtMillis(System.currentTimeMillis())
              .header("Content-Type","text/plain")
              .code(499).message("exception happened")
              .protocol(Protocol.HTTP_1_1)
              .body(body)
              .request(request)
              .build();

      final long responseReceivedMs = System.currentTimeMillis();
      final Buffer responseBody1 = cloneBodyForResponse(response1, mMaxBodyBytes);
      final ResponseInfo responseInfo =
          convertResponse(
              response1,
              responseBody1,
              identifier,
              mockResponse != null,
              requestStartMs,
              responseReceivedMs,
              call);
      mPlugin.reportResponse(responseInfo);
      //throw new IOException(throwable);
      //throw throwable;
      if(throwable instanceof IOException){
        throw throwable;
      }
      throw new IOException(throwable);
    }


  }


   static String getExceptionToString(Throwable e) {
    if (e == null) {
      return "";
    }
    StringWriter stringWriter = new StringWriter();
    e.printStackTrace(new PrintWriter(stringWriter));
    return stringWriter.toString();
  }


  private static byte[] bodyBufferToByteArray(final Buffer bodyBuffer, final long maxBodyBytes)
      throws IOException {
    return bodyBuffer.readByteArray(Math.min(bodyBuffer.size(), maxBodyBytes));
  }

  static Gson gson = new GsonBuilder().setPrettyPrinting().create();
  /// This method return original Request and body Buffer, while the original Request may be
  /// invalidated because body may not be read more than once
  private static Pair<Request, Buffer> cloneBodyAndInvalidateRequest(final Request request, String bodyDesc)
      throws IOException {
    ////todo OOM: 最多读取5M数据,如何实现?
    if (request.body() != null  ) {
      if(request.body().contentLength() < DEFAULT_MAX_BODY_BYTES){
        final Request.Builder builder = request.newBuilder();
        final MediaType mediaType = request.body().contentType();
        final Buffer originalBuffer = new Buffer();
        //todo 将内部的文件转换为metadata
     /* MultipartBody body = (MultipartBody) request.body();
      for (MultipartBody.Part part : body.parts()) {
        RequestBody body1 = part.body();
      }*/
        request.body().writeTo(originalBuffer);
        Buffer clonedBuffer = originalBuffer.clone();
        final RequestBody newOriginalBody =
                RequestBody.create(mediaType, originalBuffer.readByteString());
        return new Pair<>(builder.method(request.method(), newOriginalBody).build(), clonedBuffer);
      }else {
       /* StringBuilder sb = new StringBuilder("request body larger than 1MB:\n");
       sb.append(gson.toJson(MyAppHelperInterceptor.getRequestBodyMeta(request).toString()));*/
        final Buffer originalBuffer = new Buffer();
        byte[] bytes = gson.toJson(MyAppHelperInterceptor.getRequestBodyMeta(request)).getBytes();
        //originalBuffer.read(bytes);
        originalBuffer.write(bytes);
        return new Pair<>(request, originalBuffer);
      }
    }
    return new Pair<>(request, null);
  }

  private static void getRequestBodyDesc(Request request, StringBuilder sb) {
    RequestBody body = request.body();
    if(body instanceof MultipartBody){
      MultipartBody multipartBody = (MultipartBody) body;
      List<MultipartBody.Part> parts = multipartBody.parts();
      if(parts != null){
        for (MultipartBody.Part part : parts) {
          sb.append(part.headers().toString())
                  .append("\n\n");
                 // .append(part.body());
        }
      }
    }
  }

  private RequestInfo convertRequest(
      Request request,
      final Buffer bodyBuffer,
      final String identifier,
      final long requestStartMs)
      throws IOException {

    //if(!TextUtils.isEmpty(bodyDesc)){
    //  byte[] bytes = bodyDesc.getBytes();
    //  clonedBuffer = Okio.buffer(Okio.sink(new ByteArrayOutputStream(bytes.length))).buffer();
   //   clonedBuffer.write(bytes);
   // }

    //Map<String,String> map = BodyUtil.getBodyDesc(request);


    Map map = MyAppHelperInterceptor.getRequestBodyMeta(request);
    if(request.body() != null && request.body().contentLength() > mMaxBodyBytes){
      map = new HashMap();
    }
    final List<NetworkReporter.Header> headers = convertHeader(request.headers(),map);
    final RequestInfo info = new RequestInfo();
    info.requestId = identifier;
    info.timeStamp = requestStartMs;
    info.headers = headers;
    addFlipperClientTimingHeadersToRequest(info.headers, requestStartMs);
    info.method = request.method();
    info.uri = request.url().toString();
    if(requestBodyParser !=null){
      if(requestBodyParser.parseRequestBoddy(request,bodyBuffer,info,map)){
        return info;
      }
    }
    if (bodyBuffer != null) {
      if(request.body() != null && request.body().contentLength() > mMaxBodyBytes){
        info.body =  bodyBufferToByteArray(bodyBuffer, 1024*1024*1024);

        NetworkReporter.Header header = new NetworkReporter.Header("Content-Type","application/json");
        NetworkReporter.Header headerRealType = null;
        Iterator<NetworkReporter.Header> iterator = headers.iterator();
        while (iterator.hasNext()){
          NetworkReporter.Header next = iterator.next();
         if( next.name.equalsIgnoreCase("Content-Type")){
           headerRealType = new NetworkReporter.Header("real-Content-Type",next.value);
           iterator.remove();
         }
        }
        if(headerRealType != null){
          headers.add(headerRealType);
        }
        headers.add(header);
      }else {
        info.body = bodyBufferToByteArray(bodyBuffer, mMaxBodyBytes);
        bodyBuffer.close();
      }

    }

    return info;
  }

  /**
   * 适用于使用了应用拦截器加密后,这里解密并打印到flipper中去的情况 修改request不会影响网络请求
   * @param requestBodyParser
   */
  public static void setRequestBodyParser(RequestBodyParser requestBodyParser) {
    FlipperOkhttpInterceptor.requestBodyParser = requestBodyParser;
  }

  static RequestBodyParser requestBodyParser;



  private static Buffer cloneBodyForResponse(final Response response, long maxBodyBytes)
      throws IOException {
    if (response.body() != null
        && response.body().source() != null
        && response.body().source().buffer() != null) {
      final BufferedSource source = response.body().source();
      source.request(maxBodyBytes);
      return source.buffer().clone();
    }
    return null;
  }

  /**
   * 检测是否为流式响应(SSE、大文件下载等)
   * 这些响应不能阻塞读取,否则会导致 intercept 方法长时间不返回
   */
  private static boolean isStreamingResponse(Response response) {
    if (response == null || response.body() == null) {
      return false;
    }

    String contentType = response.header("Content-Type");
    
    // 检测 SSE (Server-Sent Events)
    if (contentType != null && contentType.contains("text/event-stream")) {
      return true;
    }
    
    // 检测媒体文件和压缩文件 (image/video/audio/压缩文件); 图片由 FlipperImageResponseUtil 单独处理
    if (contentType != null) {
      String lowerContentType = contentType.toLowerCase();
      if (lowerContentType.startsWith("image/")) {
        return false;
      }
      if (lowerContentType.startsWith("video/")
          || lowerContentType.startsWith("audio/")
          || lowerContentType.contains("application/zip")
          || lowerContentType.contains("application/x-rar")
          || lowerContentType.contains("application/x-7z")
          || lowerContentType.contains("application/x-gzip")
          || lowerContentType.contains("application/x-tar")
          || lowerContentType.contains("application/octet-stream")) {
        return true;
      }
    }
    
    // 检测 chunked 编码 (通常用于流式传输)
    String transferEncoding = response.header("Transfer-Encoding");
    if ("chunked".equalsIgnoreCase(transferEncoding)) {
      return true;
    }
    
    // 检测大文件 (>10MB),避免阻塞等待大文件下载完成
    long contentLength = response.body().contentLength();
    if (contentLength > 10 * 1024 * 1024) {
      return true;
    }
    
    return false;
  }

  /**
   * 包装流式响应,使用 Tee 机制在数据流过时同步记录,不阻塞原始流
   * 这样 SSE/大文件下载可以立即返回,同时记录前 1MB 数据到 Flipper
   */
  /** 每次新建 SimpleDateFormat,避免静态实例在并发 intercept 下的线程安全问题。 */
  private static String formatFlipperLocalTime(long epochMs) {
    return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
        .format(new Date(epochMs));
  }

  /**
   * 仅供 Flipper 展示,不挂到真实 OkHttp 请求上,因此不会发往后台。(命名与 MyAppHelperInterceptor 的 flipper- 前缀一致)
   */
  private static void addFlipperClientTimingHeadersToRequest(
      List<NetworkReporter.Header> headers, long requestStartMs) {
    headers.add(
        new NetworkReporter.Header(
            "flipper-client-request-start-ms", String.valueOf(requestStartMs)));
    headers.add(
        new NetworkReporter.Header(
            "flipper-client-request-start", formatFlipperLocalTime(requestStartMs)));
  }

  private static void addFlipperClientTimingHeadersToResponse(
      List<NetworkReporter.Header> headers,
      long requestStartMs,
      long responseReceivedMs) {
    headers.add(
        new NetworkReporter.Header(
            "flipper-client-response-received-ms", String.valueOf(responseReceivedMs)));
    headers.add(
        new NetworkReporter.Header(
            "flipper-client-response-received", formatFlipperLocalTime(responseReceivedMs)));
    headers.add(
        new NetworkReporter.Header(
            "flipper-client-elapsed-ms", String.valueOf(responseReceivedMs - requestStartMs)));
  }

  private Response wrapStreamingResponse(
      final Response response,
      final String identifier,
      final boolean isMock,
      final long requestStartMs,
      final long responseReceivedMs,
      final okhttp3.Call call) {
    final ResponseBody originalBody = response.body();
    if (originalBody == null) {
      return response;
    }
    
    // 创建日志 buffer,用于记录流式数据
    final Buffer loggingBuffer = new Buffer();
    final long[] totalBytesRead = {0};
    final boolean[] hasReported = {false};
    final boolean isSSE = response.header("Content-Type") != null && response.header("Content-Type").contains("text/event-stream");
    
    // 同一个 ResponseBody 的 source() 必须返回同一实例,否则预读到缓冲区的数据会丢失
    final BufferedSource wrappedSource = Okio.buffer(new ForwardingSource(originalBody.source()) {
          @Override
          public long read(Buffer sink, long byteCount) throws IOException {
            long bytesRead = super.read(sink, byteCount);
            
            if (bytesRead > 0) {
              totalBytesRead[0] += bytesRead;
              
              // 同时写入日志 buffer (只记录前 1MB)
              if (loggingBuffer.size() < mMaxBodyBytes) {
                // 计算还能记录多少
                long bytesToLog = Math.min(bytesRead, mMaxBodyBytes - loggingBuffer.size());
                // 从 sink 复制刚读取的数据到 loggingBuffer
                Buffer tempBuffer = sink.clone();
                // 定位到刚读取的数据位置
                long skipBytes = sink.size() - bytesRead;
                if (skipBytes > 0) {
                  tempBuffer.skip(skipBytes);
                }
                loggingBuffer.write(tempBuffer, bytesToLog);
                
                // 收到小段数据后,立刻往flipper上报已经累计收到多少数据,从而实现类似桌面浏览器的打字机效果
                if (isSSE) {
                  try {
                    Buffer clone = loggingBuffer.clone();
                    ResponseInfo responseInfo =
                        convertResponse(
                            response,
                            clone,
                            identifier,
                            isMock,
                            requestStartMs,
                            responseReceivedMs,
                            call);
                    responseInfo.headers.add(
                        new NetworkReporter.Header(
                            "X-Stream-Logged-Bytes", String.valueOf(loggingBuffer.size())));
                    responseInfo.headers.add(
                        new NetworkReporter.Header("X-Stream-Status", "streaming"));
                    mPlugin.reportResponse(responseInfo);
                  } catch (Exception e) {
                    e.printStackTrace();
                  }
                }
              }
            }
            
            // 流结束时上报完整信息
            if (bytesRead == -1 && !hasReported[0]) {
              hasReported[0] = true;
              try {
                ResponseInfo responseInfo =
                    convertResponse(
                        response,
                        loggingBuffer,
                        identifier,
                        isMock,
                        requestStartMs,
                        responseReceivedMs,
                        call);
                // 添加流式传输的元数据
                responseInfo.headers.add(
                    new NetworkReporter.Header(
                        "X-Stream-Total-Bytes", String.valueOf(totalBytesRead[0])));
                responseInfo.headers.add(
                    new NetworkReporter.Header(
                        "X-Stream-Logged-Bytes", String.valueOf(loggingBuffer.size())));
                mPlugin.reportResponse(responseInfo);
              } catch (Exception e) {
                e.printStackTrace();
              }
            }
            
            return bytesRead;
          }
        });

    // 创建包装的 ResponseBody
    ResponseBody wrappedBody = new ResponseBody() {
      @Override
      public MediaType contentType() {
        return originalBody.contentType();
      }

      @Override
      public long contentLength() {
        return originalBody.contentLength();
      }

      @Override
      public BufferedSource source() {
        return wrappedSource;
      }
    };
    
    return response.newBuilder()
            .body(wrappedBody)
            .build();
  }

  private ResponseInfo convertResponse(
      Response response,
      Buffer bodyBuffer,
      String identifier,
      boolean isMock,
      long requestStartMs,
      long responseReceivedMs,
      okhttp3.Call call)
      throws IOException {
    byte[] bodyBytes = null;
    if (bodyBuffer != null) {
      bodyBytes = bodyBufferToByteArray(bodyBuffer, mMaxBodyBytes);
      bodyBuffer.close();
    }
    return convertResponseWithBytes(
        response, bodyBytes, identifier, isMock, requestStartMs, responseReceivedMs, call);
  }

  /**
   * 供 {@link FlipperImageResponseUtil} 构造上报用 {@link ResponseInfo}(可指定任意长度 body,如缩略图)。
   */
  ResponseInfo convertResponseWithBytes(
      Response response,
      @Nullable byte[] bodyBytes,
      String identifier,
      boolean isMock,
      long requestStartMs,
      long responseReceivedMs,
      okhttp3.Call call) {
    final List<NetworkReporter.Header> headers = convertHeader(response.headers(), null);
    addFlipperClientTimingHeadersToResponse(headers, requestStartMs, responseReceivedMs);
    appendPerfHeaders(headers, call);
    final ResponseInfo info = new ResponseInfo();
    info.requestId = identifier;
    info.timeStamp = response.receivedResponseAtMillis();
    info.statusCode = response.code();
    info.headers = headers;
    info.isMock = isMock;
    info.body = bodyBytes;
    return info;
  }

  private static void appendPerfHeaders(List<NetworkReporter.Header> headers, okhttp3.Call call) {
      if (call == null) {
          headers.add(new NetworkReporter.Header("perf-error", "Call is null from chain.call()"));
          return;
      }
      headers.add(new NetworkReporter.Header("perf-debug-call-hash", String.valueOf(System.identityHashCode(call))));
      headers.add(new NetworkReporter.Header("perf-debug-map-size", String.valueOf(FlipperPerfEventListener.CALL_TIMINGS_MAP.size())));
      FlipperPerfEventListener.CallTimings timings = FlipperPerfEventListener.CALL_TIMINGS_MAP.get(call);
      if (timings == null) {
          // let's try to find it by iteration in case of wrapper
          String callStr = call.toString();
          for (Map.Entry<okhttp3.Call, FlipperPerfEventListener.CallTimings> entry : FlipperPerfEventListener.CALL_TIMINGS_MAP.entrySet()) {
              if (entry.getKey().toString().equals(callStr) || entry.getKey().request().url().equals(call.request().url())) {
                  timings = entry.getValue();
                  headers.add(new NetworkReporter.Header("perf-debug-found-by", "iteration-match"));
                  break;
              }
          }
      }
      if (timings == null) {
           headers.add(new NetworkReporter.Header("perf-error", "Timings completely not found for call"));
           return;
      }
      
      if (timings.dnsEndMs > 0 && timings.dnsStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-dns-ms", String.valueOf(timings.dnsEndMs - timings.dnsStartMs)));
      }
      if (timings.dnsHost != null && !timings.dnsHost.isEmpty()) {
          headers.add(new NetworkReporter.Header("perf-dns-host", timings.dnsHost));
      }
      if (timings.dnsAddresses != null && !timings.dnsAddresses.isEmpty()) {
          headers.add(new NetworkReporter.Header("perf-dns-addrs", timings.dnsAddresses));
      }
      if (timings.connectPeerIp != null && !timings.connectPeerIp.isEmpty()) {
          headers.add(new NetworkReporter.Header("perf-connect-peer-ip", timings.connectPeerIp));
          if (timings.connectPeerPort > 0) {
              headers.add(
                  new NetworkReporter.Header("perf-connect-peer-port", String.valueOf(timings.connectPeerPort)));
          }
      }
      if (timings.connectEndMs > 0 && timings.connectStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-connect-ms", String.valueOf(timings.connectEndMs - timings.connectStartMs)));
      }
      if (timings.secureConnectEndMs > 0 && timings.secureConnectStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-tls-ms", String.valueOf(timings.secureConnectEndMs - timings.secureConnectStartMs)));
      }
      if (timings.tlsVersion != null && !timings.tlsVersion.isEmpty()) {
          headers.add(new NetworkReporter.Header("perf-tls-version", timings.tlsVersion));
      }
      if (timings.tlsCipherSuite != null && !timings.tlsCipherSuite.isEmpty()) {
          headers.add(new NetworkReporter.Header("perf-tls-cipher", timings.tlsCipherSuite));
      }
      if (timings.requestHeadersEndMs > 0 && timings.requestHeadersStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-req-header-ms", String.valueOf(timings.requestHeadersEndMs - timings.requestHeadersStartMs)));
      }
      if (timings.requestBodyEndMs > 0 && timings.requestBodyStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-req-body-ms", String.valueOf(timings.requestBodyEndMs - timings.requestBodyStartMs)));
      }
      if (timings.responseHeadersEndMs > 0 && timings.responseHeadersStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-resp-header-ms", String.valueOf(timings.responseHeadersEndMs - timings.responseHeadersStartMs)));
      }
      if (timings.responseHeadersStartMs > 0 && timings.callStartMs > 0) {
          headers.add(new NetworkReporter.Header("perf-ttfb-ms", String.valueOf(timings.responseHeadersStartMs - timings.callStartMs)));
      }
  }

  private static List<NetworkReporter.Header> convertHeader(Headers headers, Map metaMap) {
    final List<NetworkReporter.Header> list = new ArrayList<>(headers.size());

    // Iterate by index so duplicate header names are all preserved (names()+get() collapses them).
    for (int i = 0; i < headers.size(); i++) {
      list.add(new NetworkReporter.Header(headers.name(i), headers.value(i)));
    }
    if(metaMap != null){
      for (Object key : metaMap.keySet()) {
        list.add(new NetworkReporter.Header("meta-"+key, metaMap.get(key)+""));
      }
    }
    return list;
  }

  private void registerMockResponse(PartialRequestInfo partialRequest, ResponseInfo response) {
    if (!mMockResponseMap.containsKey(partialRequest)) {
      mMockResponseMap.put(partialRequest, response);
    }
  }

  @Nullable
  private Response getMockResponse(Request request) {
    final String url = request.url().toString();
    final String method = request.method();
    final PartialRequestInfo partialRequest = new PartialRequestInfo(url, method);

    if (!mMockResponseMap.containsKey(partialRequest)) {
      return null;
    }
    ResponseInfo mockResponse = mMockResponseMap.get(partialRequest);
    if (mockResponse == null) {
      return null;
    }

    final Response.Builder builder = new Response.Builder();
    builder
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(mockResponse.statusCode)
        .message(mockResponse.statusReason)
        .receivedResponseAtMillis(System.currentTimeMillis())
        .body(ResponseBody.create(MediaType.parse("application/text"), mockResponse.body));

    if (mockResponse.headers != null && !mockResponse.headers.isEmpty()) {
      for (final NetworkReporter.Header header : mockResponse.headers) {
        if (!TextUtils.isEmpty(header.name) && !TextUtils.isEmpty(header.value)) {
          builder.header(header.name, header.value);
        }
      }
    }
    return builder.build();
  }

  @Nullable
  private ResponseInfo convertFlipperObjectRouteToResponseInfo(FlipperObject route) {
    final String data = route.getString("data");
    final String requestUrl = route.getString("requestUrl");
    final String method = route.getString("method");
    FlipperArray headersArray = route.getArray("headers");
    if (TextUtils.isEmpty(requestUrl) || TextUtils.isEmpty(method)) {
      return null;
    }
    final int statusCode = route.getInt("status");

    final ResponseInfo mockResponse = new ResponseInfo();
    mockResponse.body = data.getBytes();
    mockResponse.statusCode = HttpURLConnection.HTTP_OK;
    mockResponse.statusCode = statusCode;
    mockResponse.statusReason = "OK";
    if (headersArray != null) {
      final List<NetworkReporter.Header> headers = new ArrayList<>();
      for (int j = 0; j < headersArray.length(); j++) {
        final FlipperObject header = headersArray.getObject(j);
        headers.add(new NetworkReporter.Header(header.getString("key"), header.getString("value")));
      }
      mockResponse.headers = headers;
    }
    return mockResponse;
  }

  @Override
  public void onConnect(FlipperConnection connection) {
    connection.receive(
        "mockResponses",
        new FlipperReceiver() {
          @Override
          public void onReceive(FlipperObject params, FlipperResponder responder) throws Exception {
            FlipperArray array = params.getArray("routes");
            mMockResponseMap.clear();
            for (int i = 0; i < array.length(); i++) {
              final FlipperObject route = array.getObject(i);
              final String requestUrl = route.getString("requestUrl");
              final String method = route.getString("method");
              ResponseInfo mockResponse = convertFlipperObjectRouteToResponseInfo(route);
              if (mockResponse != null) {
                registerMockResponse(new PartialRequestInfo(requestUrl, method), mockResponse);
              }
            }
            responder.success();
          }
        });
  }

  @Override
  public void onDisconnect() {
    mMockResponseMap.clear();
  }
}

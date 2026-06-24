# Phân tích và tối ưu JVM cho endpoint `/process`

## 1. Vấn đề tìm thấy

Đoạn code ban đầu:

```java
@GetMapping("/process")
public String processData() {
    long startTime = System.currentTimeMillis();
    String result = "";
    for (int i = 0; i < 150_000; i++) {
        result += " " + i;
    }
    long endTime = System.currentTimeMillis();
    return "Processing finished in " + (endTime - startTime) + " ms. Result length: " + result.length();
}
```

Vấn đề chính là **High GC Churn / allocation churn**, không phải memory leak theo nghĩa nghiêm ngặt.

Lý do:

- `String` trong Java là immutable. Mỗi lần `result += ...` sẽ tạo ra một chuỗi mới.
- Mỗi vòng lặp phải copy nội dung cũ của `result` sang object mới, sau đó nối thêm `" "` và `i`.
- Các chuỗi trung gian nhanh chóng không còn được tham chiếu và trở thành rác.
- JVM phải cấp phát và thu gom rất nhiều object tạm trong thời gian ngắn, gây tăng CPU, tăng pause GC và tăng latency của request.

Tác động khi endpoint bị gọi nhiều lần hoặc gọi đồng thời:

- Thời gian xử lý tăng mạnh.
- Young GC xảy ra liên tục.
- CPU bị tốn vào việc cấp phát object, copy mảng ký tự/byte và chạy GC.
- Throughput của ứng dụng Spring Boot giảm.
- Nếu heap nhỏ hoặc concurrency cao, có thể xuất hiện `OutOfMemoryError: Java heap space`, nhưng đây là hệ quả của allocation pressure, không phải do object bị giữ lại mãi mãi.

## 2. Bằng chứng cần thu thập

### Bằng VisualVM

Khi gọi `/process`, có thể quan sát trong VisualVM:

<img title="VisualVM" alt="VisualVM" src="/VisualVM.png">

- Tab **Monitor**:
  - Heap tăng nhanh trong lúc request đang chạy.
  - Heap giảm sau các lần GC, cho thấy object tạm được thu gom.
  - GC activity cao bất thường so với logic nghiệp vụ rất đơn giản.
- Tab **Sampler / Profiler - CPU**:
  - Hotspot có thể nằm ở các hàm liên quan đến nối chuỗi và copy dữ liệu, ví dụ:
    - `java.lang.StringConcatHelper`
    - `java.lang.StringBuilder`
    - `java.util.Arrays.copyOf`
    - các hàm tạo `String`
- Tab **Sampler / Profiler - Memory**:
  - Số lượng object `String`, `byte[]` hoặc `char[]` được tạo rất lớn.
  - Sau khi GC, phần lớn object trung gian biến mất, nên retained memory không tăng liên tục.

Kết luận từ VisualVM:

- Nếu heap sau Full GC quay về gần mức ban đầu thì không có dấu hiệu memory leak rõ ràng.
- Nếu allocation rate và GC activity tăng cao trong lúc endpoint chạy thì đây là high GC churn.

### Bằng GC log

Bật GC log khi chạy ứng dụng:

```bash
java -Xms256m -Xmx256m -Xlog:gc*,safepoint:file=logs/gc.log:time,uptime,level,tags -jar target/jvm-0.0.1-SNAPSHOT.jar
```
<img title="VisualVM" alt="VisualVM" src="/GClog.png">
Dấu hiệu thường thấy trong GC log:

```text
[info][gc] GC(13) Pause Young (Normal) (G1 Evacuation Pause)
[info][gc] GC(14) Pause Young (Normal) (G1 Evacuation Pause)
[info][gc] GC(15) Pause Young (Normal) (G1 Evacuation Pause)
```

Nếu gọi endpoint nhiều lần, log có thể xuất hiện nhiều lần Young GC gần nhau. Điều này cho thấy Eden bị lấp đầy nhanh do object tạm.

Dấu hiệu phân biệt với memory leak:

- Sau GC, heap used giảm đáng kể.
- Old generation không tăng liên tục qua nhiều request.
- Không có một tập object lớn nào bị giữ lại sau Full GC.

## 3. Nguyên nhân gốc rễ trong code

Nguyên nhân nằm ở dòng:

```java
result += " " + i;
```

Trong Java, phép nối chuỗi trong vòng lặp với `String` có chi phí rất cao. Về bản chất, mỗi lần lặp tạo một chuỗi mới có kích thước lớn hơn chuỗi cũ. Khi `result` càng dài, mỗi lần nối chuỗi càng phải copy nhiều dữ liệu hơn.

Do đó độ phức tạp không còn là O(n), mà tiến gần **O(n^2)** theo tổng số ký tự bị copy.

Ví dụ với 150.000 lần lặp:

- Chuỗi kết quả cuối cùng chỉ dài khoảng gần 1 MB.
- Nhưng tổng lượng dữ liệu trung gian được cấp phát và copy có thể lớn hơn rất nhiều lần.
- Những object trung gian không được sử dụng nữa nên tạo áp lực lên Young Generation và GC.

Đây là anti-pattern phổ biến:

```java
String s = "";
for (...) {
    s += value;
}
```

## 4. Code đã sửa

Endpoint đã được cài trong `ProcessController` và sử dụng `StringBuilder`:

```java
@RestController
public class ProcessController {

    private static final int ITEM_COUNT = 150_000;
    private static final int ESTIMATED_CHARS_PER_ITEM = 8;

    @GetMapping("/process")
    public String processData() {
        long startTime = System.currentTimeMillis();

        StringBuilder result = new StringBuilder(ITEM_COUNT * ESTIMATED_CHARS_PER_ITEM);
        for (int i = 0; i < ITEM_COUNT; i++) {
            result.append(' ').append(i);
        }

        long endTime = System.currentTimeMillis();
        return "Processing finished in " + (endTime - startTime)
                + " ms. Result length: " + result.length();
    }
}
```

Lợi ích:

- `StringBuilder` dùng buffer nội bộ có thể mở rộng, không tạo chuỗi mới ở mỗi vòng lặp.
- `append(' ')` tránh tạo thêm object `String` cho dấu cách.
- `append(i)` ghi số trực tiếp vào buffer.
- Pre-size buffer bằng `ITEM_COUNT * ESTIMATED_CHARS_PER_ITEM` giúp giảm số lần mở rộng và copy buffer.
- `StringBuilder` được tạo mới trong từng request nên không có vấn đề chia sẻ state giữa các thread.

Nếu kết quả thực tế quá lớn và cần trả về client, nên cân nhắc:

- Streaming response thay vì build toàn bộ chuỗi trong memory.
- Giới hạn kích thước output.
- Cache kết quả nếu nội dung lặp lại và chấp nhận được về memory.
- Chuyển tác vụ nặng sang background job nếu endpoint có nguy cơ timeout.

## 5. JVM flags để tối ưu và quan sát

### Cấu hình heap ổn định cho demo/test

```bash
-Xms256m -Xmx256m
```

Đặt `Xms` bằng `Xmx` giúp heap ổn định hơn khi benchmark và tránh nhiều biến động do JVM resize heap.

### Bật GC log

Với Java 21:

```bash
-Xlog:gc*,safepoint:file=logs/gc.log:time,uptime,level,tags
```

Dùng để xem:

- Tần suất GC.
- Thời gian pause.
- Heap trước/sau GC.
- Loại GC đang xảy ra.

### Tạo heap dump khi OOM

```bash
-XX:+HeapDumpOnOutOfMemoryError
-XX:HeapDumpPath=logs/heapdump.hprof
```

Dùng heap dump với VisualVM, Eclipse MAT hoặc JProfiler để xác định object nào đang giữ memory.

### Dùng G1GC

Với Java 21, G1GC thường là lựa chọn mặc định phù hợp cho service Spring Boot:

```bash
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
```

`MaxGCPauseMillis` là mục tiêu mềm, không phải cam kết tuyệt đối. Nếu code tạo quá nhiều object tạm, GC tuning chỉ giảm tác động một phần; sửa code vẫn là quan trọng nhất.

### Native Memory Tracking khi cần phân tích ngoài heap

```bash
-XX:NativeMemoryTracking=summary
```

Sau đó có thể dùng:

```bash
jcmd <pid> VM.native_memory summary
```

Dùng khi nghi ngờ có vấn đề native memory, thread stack, class metadata hoặc direct buffer. Với bài này, nguyên nhân chính nằm trên Java heap.

## 6. Kết luận

Vấn đề của endpoint `/process` là nối chuỗi bằng `String` trong vòng lặp lớn, gây ra nhiều object tạm, copy dữ liệu lặp lại và làm GC hoạt động liên tục. Đây là **High GC Churn** và có thể gây latency cao, throughput thấp, thậm chí OOM khi heap nhỏ hoặc request đồng thời nhiều.

Hướng xử lý đúng là thay `String +=` bằng `StringBuilder`, pre-size buffer hợp lý, đo lại bằng VisualVM/GC log, và chỉ tuning JVM sau khi đã sửa allocation pattern trong code.

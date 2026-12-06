package com.yj.recipedrawer;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import com.google.mlkit.genai.common.DownloadCallback;
import com.google.mlkit.genai.common.FeatureStatus;
import com.google.mlkit.genai.common.GenAiException;
import com.google.mlkit.genai.prompt.GenerateContentRequest;
import com.google.mlkit.genai.prompt.GenerateContentResponse;
import com.google.mlkit.genai.prompt.Generation;
import com.google.mlkit.genai.prompt.ImagePart;
import com.google.mlkit.genai.prompt.TextPart;
import com.google.mlkit.genai.prompt.java.GenerativeModelFutures;

import java.util.concurrent.TimeUnit;

/**
 * 폰 내장 AI (Gemini Nano). 인터넷·키·비용 없이 휴대폰 안에서 글과 사진을 정리한다.
 * 결과는 Listener 로 돌려주고, 화면 쪽에서 JavaScript 로 넘긴다.
 */
public class OnDeviceAi {

    public interface Listener {
        void onStatus(String status);                    // available / downloadable / downloading / unavailable / error:...
        void onDownload(String state, long bytes);       // started / progress / done / failed
        void onResult(String id, boolean ok, String text);
    }

    private final Listener listener;
    private GenerativeModelFutures model;

    public OnDeviceAi(Listener listener) {
        this.listener = listener;
    }

    private synchronized GenerativeModelFutures model() {
        if (model == null) model = GenerativeModelFutures.from(Generation.INSTANCE.getClient());
        return model;
    }

    public void checkStatus() {
        new Thread(() -> {
            try {
                int st = model().checkStatus().get(20, TimeUnit.SECONDS);
                String s;
                if (st == FeatureStatus.AVAILABLE) s = "available";
                else if (st == FeatureStatus.DOWNLOADABLE) s = "downloadable";
                else if (st == FeatureStatus.DOWNLOADING) s = "downloading";
                else s = "unavailable";
                listener.onStatus(s);
            } catch (Throwable e) {
                listener.onStatus("error:" + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        }).start();
    }

    public void download() {
        try {
            model().download(new DownloadCallback() {
                @Override
                public void onDownloadStarted(long bytesToDownload) {
                    listener.onDownload("started", bytesToDownload);
                }

                @Override
                public void onDownloadProgress(long totalBytesDownloaded) {
                    listener.onDownload("progress", totalBytesDownloaded);
                }

                @Override
                public void onDownloadCompleted() {
                    listener.onDownload("done", 0);
                }

                @Override
                public void onDownloadFailed(GenAiException e) {
                    listener.onDownload("failed", 0);
                }
            });
        } catch (Throwable e) {
            listener.onDownload("failed", 0);
        }
    }

    /** 글(또는 사진+글)을 넣고 답을 받는다. imageBase64 가 비어 있으면 글만. */
    public void generate(final String id, final String prompt, final String imageBase64) {
        new Thread(() -> {
            try {
                GenerateContentRequest req;
                if (imageBase64 != null && !imageBase64.isEmpty()) {
                    byte[] b = Base64.decode(imageBase64, Base64.DEFAULT);
                    Bitmap bmp = BitmapFactory.decodeByteArray(b, 0, b.length);
                    req = new GenerateContentRequest.Builder(new ImagePart(bmp), new TextPart(prompt)).build();
                } else {
                    req = new GenerateContentRequest.Builder(new TextPart(prompt)).build();
                }
                GenerateContentResponse res = model().generateContent(req).get(180, TimeUnit.SECONDS);
                String text = res.getCandidates().get(0).getText();
                listener.onResult(id, true, text == null ? "" : text);
            } catch (Throwable e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                listener.onResult(id, false, c.getClass().getSimpleName() + ": " + c.getMessage());
            }
        }).start();
    }
}

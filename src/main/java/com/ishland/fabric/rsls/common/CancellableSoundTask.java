package com.ishland.fabric.rsls.common;

public interface CancellableSoundTask extends Runnable {

    void rsls$cancel();

    static CancellableSoundTask of(Runnable task, Runnable onCancel) {
        return new CancellableSoundTask() {
            @Override
            public void run() {
                task.run();
            }

            @Override
            public void rsls$cancel() {
                onCancel.run();
            }
        };
    }

}

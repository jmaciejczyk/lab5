package com.example.lab5

import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle

class MainActivity : AppCompatActivity() {
    private lateinit var glSurfaceView: MyGLSurfaceView
    private lateinit var mySensor: MySensor

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        glSurfaceView = MyGLSurfaceView(applicationContext)
        setContentView(glSurfaceView)

        mySensor = MySensor(this) { tiltX, tiltY ->
            glSurfaceView.updateTilt(tiltX, tiltY)
        }
    }

    override fun onResume() {
        super.onResume()
        glSurfaceView.onResume()
        mySensor.start()
    }

    override fun onPause() {
        super.onPause()
        mySensor.stop()
        glSurfaceView.onPause()
    }
}
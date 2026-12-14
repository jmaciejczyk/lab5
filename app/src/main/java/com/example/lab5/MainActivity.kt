package com.example.lab5

import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle

class MainActivity : AppCompatActivity() {
    private lateinit var glSurfaceView: MyGLSurfaceView
    private lateinit var mySensor: MySensor
    private lateinit var myVibrator: MyVibrator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        myVibrator = MyVibrator(applicationContext)
        glSurfaceView = MyGLSurfaceView(applicationContext) { impactIntensity ->
            myVibrator.vibrateImpact(impactIntensity)
        }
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
        myVibrator.cancel()
        glSurfaceView.onPause()
    }
}
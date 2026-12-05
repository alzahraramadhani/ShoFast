package com.shofast.app.di

import android.content.Context
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.security.SharedPrefsKeyValueBackend
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SecurityModule {

    @Provides
    @Singleton
    fun provideAead(@ApplicationContext context: Context): Aead {
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(
                context,
                SecurePrefsManager.TINK_KEYSET_NAME,
                SecurePrefsManager.TINK_PREF_FILE_NAME,
            )
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(SecurePrefsManager.MASTER_KEY_URI)
            .build()
            .keysetHandle
        return keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    @Provides
    @Singleton
    fun provideEncryptedKeyValueBackend(
        @ApplicationContext context: Context,
    ): EncryptedKeyValueBackend {
        val prefs = context.getSharedPreferences(
            SecurePrefsManager.PREFS_FILE_NAME,
            Context.MODE_PRIVATE,
        )
        return SharedPrefsKeyValueBackend(prefs)
    }

    @Provides
    @Singleton
    fun provideSecurePrefsManager(
        aead: Aead,
        backend: EncryptedKeyValueBackend,
        urlValidator: ServerUrlValidator,
    ): SecurePrefsManager = SecurePrefsManager(aead, backend, urlValidator)
}
